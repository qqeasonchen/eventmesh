/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.apache.eventmesh.protocol.a2a;

import org.apache.eventmesh.protocol.a2a.model.AgentCard;

import org.apache.http.HttpResponse;
import org.apache.http.client.config.RequestConfig;
import org.apache.http.client.methods.HttpDelete;
import org.apache.http.client.methods.HttpGet;
import org.apache.http.client.methods.HttpPost;
import org.apache.http.entity.StringEntity;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.impl.client.HttpClients;
import org.apache.http.util.EntityUtils;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.cloudevents.CloudEvent;
import io.cloudevents.core.builder.CloudEventBuilder;

import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * A2A Java SDK client for Agent developers.
 *
 * <p>Provides a simple API to:
 * <ul>
 *   <li>Register and publish AgentCard</li>
 *   <li>Send A2A tasks to other agents via Gateway REST API</li>
 *   <li>Subscribe to and handle incoming A2A requests via transport</li>
 *   <li>Send heartbeat to keep agent card alive</li>
 * </ul>
 */
public class A2AClient implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(A2AClient.class);
    private static final ObjectMapper objectMapper = new ObjectMapper();

    private final String gatewayUrl;
    private final String namespace;
    private final String agentName;
    private final AgentCard agentCard;
    private final long heartbeatIntervalMs;
    private final CloseableHttpClient httpClient;

    /** #5482: optional bearer token for the gateway REST plane (Authorization header). */
    private final String token;

    private volatile boolean started = false;
    private ScheduledExecutorService heartbeatExecutor;
    /**
     * Virtual-thread executor for async task submission ({@link #sendTask}). Blocking HTTP runs on
     * virtual threads instead of {@code ForkJoinPool.commonPool}, so the shared pool isn't starved.
     */
    private final ExecutorService asyncExecutor = Executors.newVirtualThreadPerTaskExecutor();
    private RequestHandler requestHandler;

    private A2AMessageTransport transport;
    private String requestSubscriptionId;

    A2AClient(Builder builder) {
        this.gatewayUrl = builder.gatewayUrl;
        this.namespace = builder.namespace;
        this.agentName = builder.agentName;
        this.agentCard = builder.agentCard;
        this.heartbeatIntervalMs = builder.heartbeatIntervalMs;
        this.token = builder.token;
        // #5482: sane defaults — socket timeout 0 means "block forever" (a hung gateway wedged
        // the client), and the pool's default 2-per-route cap starved once a few responses
        // went unconsumed. 30s socket / 10s connect / 20-per-route keeps a stuck call failing
        // fast instead of leaking a thread.
        RequestConfig config = RequestConfig.custom()
            .setConnectTimeout(10_000)
            .setSocketTimeout(builder.socketTimeoutMs > 0 ? builder.socketTimeoutMs : 30_000)
            .setConnectionRequestTimeout(10_000)
            .build();
        this.httpClient = HttpClients.custom()
            .setDefaultRequestConfig(config)
            .setMaxConnPerRoute(20)
            .setMaxConnTotal(50)
            .build();
    }

    public static Builder builder() {
        return new Builder();
    }

    // =========================================================================
    // Lifecycle
    // =========================================================================

    public void start() throws Exception {
        if (started) {
            return;
        }
        registerAgentCard();
        startHeartbeat();
        started = true;
        log.info("A2AClient started: agent={}, namespace={}", agentName, namespace);
    }

    public void shutdown() throws Exception {
        if (heartbeatExecutor != null) {
            heartbeatExecutor.shutdownNow();
        }
        asyncExecutor.shutdownNow();
        if (transport != null && requestSubscriptionId != null) {
            transport.unsubscribe(requestSubscriptionId);
            requestSubscriptionId = null;
        }
        httpClient.close();
        started = false;
        log.info("A2AClient shutdown: agent={}", agentName);
    }

    @Override
    public void close() throws Exception {
        shutdown();
    }

    // =========================================================================
    // AgentCard Registration
    // =========================================================================

    public void registerAgentCard() throws Exception {
        // #5482: register against the REAL gateway route (POST /a2a/agents, body = AgentCard,
        // id = card.name). The old /a2a/cards/card/{org}/{unit}/{agent} route never existed in
        // the shipped handler — registration always failed with 404 on a stock runtime.
        String url = gatewayUrl + "/a2a/agents";
        String body = objectMapper.writeValueAsString(agentCard);

        HttpPost post = new HttpPost(url);
        post.setHeader("Content-Type", "application/json");
        if (token != null) {
            post.setHeader("Authorization", "Bearer " + token);
        }
        post.setEntity(new StringEntity(body, StandardCharsets.UTF_8));

        int statusCode = executeAndConsume(post);
        if (statusCode >= 400) {
            throw new RuntimeException("Failed to register agent card: HTTP " + statusCode
                + " — register via POST /a2a/agents on the A2A gateway port");
        }
        log.info("AgentCard registered: {} -> {}", agentName, statusCode);
    }

    /**
     * #5482: execute a request and ALWAYS consume + close the response entity. The previous
     * code left responses unconsumed on register/heartbeat/cancel, which exhausted the pool's
     * 2-per-route slots and made later calls block forever.
     *
     * @return the HTTP status code
     */
    private int executeAndConsume(org.apache.http.client.methods.HttpUriRequest request) throws Exception {
        try (org.apache.http.client.methods.CloseableHttpResponse response = httpClient.execute(request)) {
            if (response.getEntity() != null) {
                // Drain + close the entity so the connection returns to the pool.
                EntityUtils.consume(response.getEntity());
            }
            return response.getStatusLine().getStatusCode();
        }
    }

    // =========================================================================
    // Heartbeat
    // =========================================================================

    private void startHeartbeat() {
        heartbeatExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "a2a-client-heartbeat");
            t.setDaemon(true);
            return t;
        });
        heartbeatExecutor.scheduleAtFixedRate(this::sendHeartbeat,
            heartbeatIntervalMs, heartbeatIntervalMs, TimeUnit.MILLISECONDS);
    }

    private void sendHeartbeat() {
        try {
            // #5482: the old /a2a/heartbeat route never existed on the shipped gateway; the
            // real liveness contract is POST /a2a/agents/{agentId}/heartbeat (see A2AGatewayHttpHandler).
            HttpPost post = new HttpPost(gatewayUrl + "/a2a/agents/" + agentName + "/heartbeat");
            post.setHeader("Content-Type", "application/json");
            if (token != null) {
                post.setHeader("Authorization", "Bearer " + token);
            }
            post.setEntity(new StringEntity("{}", StandardCharsets.UTF_8));

            int status = executeAndConsume(post);
            if (status == 404) {
                // the agent went stale (liveness expired) or was deregistered — re-register
                // so heartbeats keep the card alive across a long-lived client.
                registerAgentCard();
            } else if (status >= 400) {
                log.warn("Heartbeat rejected for agent {}: HTTP {}", agentName, status);
            } else {
                log.debug("Heartbeat sent for agent: {}", agentName);
            }
        } catch (Exception e) {
            log.warn("Heartbeat failed: {}", e.getMessage());
        }
    }

    // =========================================================================
    // Task Operations (via Gateway REST)
    // =========================================================================

    public CompletableFuture<TaskResult> sendTask(String targetAgent, String message) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                return sendTaskSync(targetAgent, message, null);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }, asyncExecutor);
    }

    /**
     * Submits a task asynchronously. Returns the taskId immediately without waiting for agent response.
     * Use {@link #getTaskStatus(String)} to poll for result.
     */
    public String sendTaskAsync(String targetAgent, String message, String parentTaskId) throws Exception {
        Map<String, Object> bodyMap = new HashMap<>();
        bodyMap.put("targetAgent", targetAgent);
        bodyMap.put("message", message);
        if (parentTaskId != null) {
            bodyMap.put("parentTaskId", parentTaskId);
        }
        String body = objectMapper.writeValueAsString(bodyMap);

        // #5482: the gateway decides sync/async from the BODY "sync" field, not a mode= query
        // parameter (the old ?mode=sync was silently ignored → every call returned 202 + a
        // taskId that sendTaskSync then failed to parse as a completed result).
        HttpPost post = new HttpPost(gatewayUrl + "/a2a/tasks");
        post.setHeader("Content-Type", "application/json");
        if (token != null) {
            post.setHeader("Authorization", "Bearer " + token);
        }
        post.setEntity(new StringEntity(body, StandardCharsets.UTF_8));

        String respBody = executeForBody(post);
        TaskResult result = objectMapper.readValue(respBody, TaskResult.class);
        return result.getTaskId();
    }

    public TaskResult sendTaskSync(String targetAgent, String message, String parentTaskId) throws Exception {
        Map<String, Object> bodyMap = new HashMap<>();
        bodyMap.put("targetAgent", targetAgent);
        bodyMap.put("message", message);
        bodyMap.put("sync", true);
        if (parentTaskId != null) {
            bodyMap.put("parentTaskId", parentTaskId);
        }
        String body = objectMapper.writeValueAsString(bodyMap);

        // #5482: see sendTaskAsync — sync is requested via the body's "sync" field.
        HttpPost post = new HttpPost(gatewayUrl + "/a2a/tasks");
        post.setHeader("Content-Type", "application/json");
        if (token != null) {
            post.setHeader("Authorization", "Bearer " + token);
        }
        post.setEntity(new StringEntity(body, StandardCharsets.UTF_8));

        String respBody = executeForBody(post);
        return objectMapper.readValue(respBody, TaskResult.class);
    }

    /**
     * #5482: execute and fully consume the response, returning the body (non-2xx throws with
     * the status + body for diagnosis). Replaces the duplicated execute/toString blocks.
     */
    private String executeForBody(org.apache.http.client.methods.HttpUriRequest request) throws Exception {
        try (org.apache.http.client.methods.CloseableHttpResponse response = httpClient.execute(request)) {
            String respBody = response.getEntity() != null
                ? EntityUtils.toString(response.getEntity(), StandardCharsets.UTF_8)
                : "";
            int statusCode = response.getStatusLine().getStatusCode();
            if (statusCode >= 400) {
                throw new RuntimeException("Task operation failed: HTTP " + statusCode + " " + respBody);
            }
            return respBody;
        }
    }

    public TaskResult getTaskStatus(String taskId) throws Exception {
        HttpGet get = new HttpGet(gatewayUrl + "/a2a/tasks/" + taskId);
        if (token != null) {
            get.setHeader("Authorization", "Bearer " + token);
        }
        String respBody = executeForBody(get);
        return objectMapper.readValue(respBody, TaskResult.class);
    }

    public boolean cancelTask(String taskId) throws Exception {
        HttpDelete delete = new HttpDelete(gatewayUrl + "/a2a/tasks/" + taskId);
        if (token != null) {
            delete.setHeader("Authorization", "Bearer " + token);
        }
        // #5482: response consumed + closed (see executeAndConsume) so the pool slot returns.
        return executeAndConsume(delete) == 200;
    }

    /**
     * Subscribes to SSE status updates for a task via the /stream endpoint.
     *
     * <p>This method blocks until the stream ends (task reaches terminal state) or the
     * consumer returns {@code false} to stop early.
     *
     * @param taskId   the task ID to stream updates for
     * @param consumer callback invoked for each SSE event; receives (taskId, state, data).
     *                 Return {@code false} from the consumer to stop streaming.
     * @throws Exception if the HTTP connection fails
     */
    public void streamTaskStatus(String taskId, SseEventConsumer consumer) throws Exception {
        HttpGet get = new HttpGet(gatewayUrl + "/a2a/tasks/" + taskId + "/stream");
        get.setHeader("Accept", "text/event-stream");
        if (token != null) {
            get.setHeader("Authorization", "Bearer " + token);
        }

        HttpResponse response = httpClient.execute(get);
        int statusCode = response.getStatusLine().getStatusCode();
        if (statusCode != 200) {
            String body = response.getEntity() != null
                ? EntityUtils.toString(response.getEntity(), StandardCharsets.UTF_8)
                : "";
            throw new RuntimeException("SSE stream failed: " + statusCode + " " + body);
        }

        try (java.io.InputStream is = response.getEntity().getContent();
            java.io.BufferedReader reader = new java.io.BufferedReader(
                new java.io.InputStreamReader(is, StandardCharsets.UTF_8))) {
            String line;
            StringBuilder eventBuffer = new StringBuilder();
            while ((line = reader.readLine()) != null) {
                if (line.isEmpty()) {
                    // Empty line = event boundary
                    if (eventBuffer.length() > 0) {
                        String json = eventBuffer.toString();
                        if (json.startsWith("data: ")) {
                            json = json.substring(6);
                        }
                        try {
                            @SuppressWarnings("unchecked")
                            Map<String, Object> event = objectMapper.readValue(json, Map.class);
                            String eventTaskId = event.get("taskId") != null ? event.get("taskId").toString() : taskId;
                            String state = event.get("state") != null ? event.get("state").toString() : "";
                            String data = event.get("data") != null ? event.get("data").toString() : null;
                            if (!consumer.onEvent(eventTaskId, state, data)) {
                                return; // Consumer requested stop
                            }
                        } catch (Exception e) {
                            log.warn("Failed to parse SSE event: {}", json, e);
                        }
                        eventBuffer.setLength(0);
                    }
                } else if (line.startsWith(":")) {
                    // SSE comment / heartbeat line, ignore.
                } else {
                    if (eventBuffer.length() > 0) {
                        eventBuffer.append("\n");
                    }
                    eventBuffer.append(line);
                }
            }
        }
    }

    public List<String> listAgents() throws Exception {
        // #5482: the gateway now really serves GET /a2a/agents — response shape is
        // {"agents":[{"agentId":...,"name":...},...],"total":n} (see handleListAgents).
        HttpGet get = new HttpGet(gatewayUrl + "/a2a/agents");
        if (token != null) {
            get.setHeader("Authorization", "Bearer " + token);
        }
        String respBody = executeForBody(get);
        java.util.Map<String, Object> envelope = objectMapper.readValue(respBody,
            new com.fasterxml.jackson.core.type.TypeReference<java.util.Map<String, Object>>() {
            });
        Object agents = envelope.get("agents");
        List<String> names = new ArrayList<>();
        if (agents instanceof List) {
            for (Object o : (List<?>) agents) {
                if (o instanceof Map) {
                    Map<?, ?> card = (Map<?, ?>) o;
                    Object name = card.get("agentId") != null ? card.get("agentId") : card.get("name");
                    if (name != null) {
                        names.add(name.toString());
                    }
                }
            }
        }
        return names;
    }

    // =========================================================================
    // Request Handler (for agent-to-agent via transport)
    // =========================================================================

    public void setRequestHandler(RequestHandler handler) {
        this.requestHandler = handler;
    }

    public void setTransport(A2AMessageTransport transport) throws Exception {
        this.transport = transport;
        String requestTopic = A2ATopicFactory.agentRequestTopic(namespace, agentName);
        requestSubscriptionId = transport.subscribe(requestTopic, this::handleRequestMessage);
        log.info("Subscribed to agent request topic: {}", requestTopic);
    }

    private void handleRequestMessage(String topic, CloudEvent event) {
        if (requestHandler == null) {
            log.warn("Request received but no handler set. Dropping message on topic: {}", topic);
            return;
        }

        A2ATopicFactory.ParsedTopic parsed = A2ATopicFactory.parse(topic);
        if (parsed == null || !parsed.isRequest()) {
            return;
        }

        String taskId = event.getId();
        String message = event.getData() != null
            ? new String(event.getData().toBytes(), StandardCharsets.UTF_8)
            : "";

        log.info("Handling request: taskId={}, from={}", taskId, event.getSource());

        try {
            String result = requestHandler.handle(taskId, message);

            String gwId = gatewayIdFromSource(event);
            String responseTopic = A2ATopicFactory.gatewayResponseTopic(namespace, gwId, taskId);
            CloudEvent responseEvent = CloudEventBuilder.v1()
                .withId(UUID.randomUUID().toString())
                .withType(A2AProtocolConstants.CE_TYPE_PREFIX + "task.response")
                .withSource(java.net.URI.create("agent/" + agentName))
                .withDataContentType("application/json")
                .withData(result.getBytes(StandardCharsets.UTF_8))
                .withExtension(A2AProtocolConstants.CE_EXTENSION_A2A_METHOD, A2AProtocolConstants.OP_SEND_MESSAGE)
                .withExtension(A2AProtocolConstants.CE_EXTENSION_PROTOCOL, "A2A")
                .build();

            transport.publish(responseTopic, responseEvent);
            log.info("Response published: taskId={}, topic={}", taskId, responseTopic);
        } catch (Exception e) {
            log.error("Error handling request: taskId={}", taskId, e);
        }
    }

    private String gatewayIdFromSource(CloudEvent event) {
        if (event.getSource() == null) {
            return "default-gateway";
        }
        String source = event.getSource().toString();
        if (source.startsWith("gateway/")) {
            return source.substring("gateway/".length());
        }
        return "default-gateway";
    }

    // =========================================================================
    // Builder
    // =========================================================================

    public static class Builder {

        private String gatewayUrl = "http://localhost:10108";
        private String namespace = "global";
        private String agentName;
        private AgentCard agentCard;
        private long heartbeatIntervalMs = 30_000L;
        /** #5482: 0 means "use the client default" (30s) — 0 as an actual socket timeout is
         * "block forever", which wedges the client on a hung gateway. */
        private int socketTimeoutMs = 30_000;
        /** #5482: bearer token for the gateway REST plane (Authorization: Bearer ...). */
        private String token;

        public Builder gatewayUrl(String url) {
            this.gatewayUrl = url;
            return this;
        }

        public Builder namespace(String namespace) {
            this.namespace = namespace;
            return this;
        }

        public Builder agentName(String agentName) {
            this.agentName = agentName;
            return this;
        }

        public Builder agentCard(AgentCard card) {
            this.agentCard = card;
            return this;
        }

        public Builder heartbeatInterval(long intervalMs) {
            this.heartbeatIntervalMs = intervalMs;
            return this;
        }

        public Builder socketTimeoutMs(int timeoutMs) {
            this.socketTimeoutMs = timeoutMs;
            return this;
        }

        /** #5482: the token the gateway requires ({@code eventmesh.a2a.token} server-side). */
        public Builder token(String token) {
            this.token = token;
            return this;
        }

        public A2AClient build() {
            if (agentName == null) {
                throw new IllegalArgumentException("agentName is required");
            }
            if (agentCard == null) {
                agentCard = AgentCard.builder().name(agentName).version("1.0.0").build();
            }
            return new A2AClient(this);
        }
    }

    // =========================================================================
    // DTOs
    // =========================================================================

    @com.fasterxml.jackson.annotation.JsonIgnoreProperties(ignoreUnknown = true)
    public static class TaskResult {

        private String taskId;
        private String state;
        @com.fasterxml.jackson.annotation.JsonAlias("result")
        private String data;
        private String error;
        private String targetAgent;
        private String parentTaskId;
        private long createdAt;
        private long updatedAt;

        public String getTaskId() {
            return taskId;
        }

        public void setTaskId(String taskId) {
            this.taskId = taskId;
        }

        public String getState() {
            return state;
        }

        public void setState(String state) {
            this.state = state;
        }

        public String getData() {
            return data;
        }

        public void setData(String data) {
            this.data = data;
        }

        public String getError() {
            return error;
        }

        public void setError(String error) {
            this.error = error;
        }

        public String getTargetAgent() {
            return targetAgent;
        }

        public void setTargetAgent(String targetAgent) {
            this.targetAgent = targetAgent;
        }

        public String getParentTaskId() {
            return parentTaskId;
        }

        public void setParentTaskId(String parentTaskId) {
            this.parentTaskId = parentTaskId;
        }

        public long getCreatedAt() {
            return createdAt;
        }

        public void setCreatedAt(long createdAt) {
            this.createdAt = createdAt;
        }

        public long getUpdatedAt() {
            return updatedAt;
        }

        public void setUpdatedAt(long updatedAt) {
            this.updatedAt = updatedAt;
        }
    }

    /**
     * Handler for incoming A2A task requests from agents.
     */
    @FunctionalInterface
    public interface RequestHandler {

        String handle(String taskId, String message) throws Exception;
    }

    /**
     * Consumer for SSE task status events.
     */
    @FunctionalInterface
    public interface SseEventConsumer {

        /**
         * Called for each SSE event.
         *
         * @param taskId the task ID
         * @param state  the task state (SUBMITTED, WORKING, COMPLETED, FAILED, CANCELLED)
         * @param data   the event data (may be null)
         * @return {@code true} to continue receiving events, {@code false} to stop
         */
        boolean onEvent(String taskId, String state, String data);
    }
}
