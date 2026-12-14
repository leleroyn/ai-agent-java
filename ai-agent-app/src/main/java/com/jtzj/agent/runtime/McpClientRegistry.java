package com.jtzj.agent.runtime;

import com.jtzj.agent.core.config.AgentProperties;
import io.agentscope.core.tool.mcp.McpClientBuilder;
import io.agentscope.core.tool.mcp.McpClientWrapper;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Owns one shared {@link McpClientWrapper} per enabled {@code agent.mcp.clients.*} entry.
 *
 * <p><b>Why shared, not per-task.</b> The MCP Streamable HTTP transport holds a live connection
 * (session id, initialize handshake). {@link ToolkitFactory#build} runs once per task, so a
 * per-task client would open a fresh MCP session for every task and the framework's
 * {@code Toolkit.closeMcpClients()} — which the runner deliberately never calls — would be the
 * only thing that could release them. Instead the connections are built once at startup, reused by
 * every task's toolkit, and closed once at shutdown. Registering a shared wrapper into a fresh
 * {@code Toolkit} per task is safe: {@code registerMcpClient} only lists tools and binds thin
 * {@code McpTool} adapters that call back into this wrapper; nothing task-specific is stored in it.
 *
 * <p><b>Lazy session, degrade never fail boot.</b> {@code buildSync()} only constructs the wrapper;
 * the actual connection (initialize handshake) runs when the first task registers it and lists its
 * tools. A server that is down at startup logs a warning and is skipped, the rest of the service
 * comes up normally; a server that goes down later just fails that task's registration (logged,
 * task degrades). An unreachable MCP server is an operator condition, fixed by config/restart,
 * consistent with how the model endpoints are treated.
 */
@Component
public class McpClientRegistry {

    private static final Logger log = LoggerFactory.getLogger(McpClientRegistry.class);

    private final AgentProperties props;
    /** name -> live wrapper, in config order. Empty when disabled / nothing configured. */
    private final Map<String, McpClientWrapper> clients = new LinkedHashMap<>();

    public McpClientRegistry(AgentProperties props) {
        this.props = props;
    }

    @PostConstruct
    public void start() {
        AgentProperties.Mcp mcp = props.getMcp();
        if (!mcp.isEnabled() || mcp.getClients().isEmpty()) {
            log.info("mcp disabled or no clients configured");
            return;
        }
        for (Map.Entry<String, AgentProperties.McpClient> e : mcp.getClients().entrySet()) {
            String name = e.getKey();
            AgentProperties.McpClient c = e.getValue();
            if (!c.isEnabled()) {
                log.info("mcp client '{}' disabled, skipping", name);
                continue;
            }
            if (c.getUrl() == null || c.getUrl().isBlank()) {
                log.info("mcp client '{}' has no url, skipping", name);
                continue;
            }
            try {
                McpClientBuilder b = McpClientBuilder.create(name)
                        .streamableHttpTransport(c.getUrl().trim())
                        .timeout(Duration.ofSeconds(c.getTimeoutSeconds()));
                if (!c.getHeaders().isEmpty()) {
                    b.headers(c.getHeaders());
                }
                clients.put(name, b.buildSync());
                log.info("mcp client '{}' configured url={} (session opens on first task)",
                        name, c.getUrl());
            } catch (RuntimeException ex) {
                // Boot must not die on a down MCP server; the agent runs without it.
                log.warn("mcp client '{}' failed to start, continuing without it: {}",
                        name, rootMessage(ex));
            }
        }
        log.info("mcp registry ready clients={}", clients.keySet());
    }

    /** Live wrappers for one task's toolkit; the factory registers each into a fresh Toolkit. */
    public Map<String, McpClientWrapper> clients() {
        return Collections.unmodifiableMap(clients);
    }

    public boolean isEmpty() {
        return clients.isEmpty();
    }

    /** Names of configured-and-live clients, for the health endpoint. */
    public List<String> names() {
        return new ArrayList<>(clients.keySet());
    }

    @PreDestroy
    public void stop() {
        for (Map.Entry<String, McpClientWrapper> e : clients.entrySet()) {
            try {
                e.getValue().close();
            } catch (RuntimeException ex) {
                log.warn("mcp client '{}' close failed: {}", e.getKey(), rootMessage(ex));
            }
        }
        clients.clear();
    }

    private static String rootMessage(Throwable t) {
        Throwable root = t;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        return root.getClass().getSimpleName() + ": " + root.getMessage();
    }
}
