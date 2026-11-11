package dev.dsmnh.horizon.bridge;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.md_5.bungee.api.config.ServerInfo;
import net.md_5.bungee.config.Configuration;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * 后端节点平面对齐：按配置上报本代理可服务的子服清单。
 *
 * <p>本类只提供配置化的上报钩子与占位传输，不实现后端节点平面的帧协议、鉴权与注册流程；
 * 与后端的具体报文格式、端点及凭证由后续契约确定，本仓库不引入后端编译依赖。
 *
 * <p>默认停用；启用时上报在守护线程中执行，失败仅记录日志，不影响命令桥的离线运行。
 */
final class NodePlaneReporter {

    private static final String DEFAULT_HOST = "127.0.0.1";
    private static final int DEFAULT_PORT = 44443;
    private static final String DEFAULT_PATH = "/node/report";

    private final HorizonBridge plugin;

    private boolean enabled;
    private String host = DEFAULT_HOST;
    private int port = DEFAULT_PORT;
    private String transport = "http";
    private String path = DEFAULT_PATH;
    private String nodeId = "";
    private int timeoutMs = 2000;

    NodePlaneReporter(HorizonBridge plugin) {
        this.plugin = plugin;
    }

    static void writeDefaults(Configuration defaults) {
        defaults.set("node-plane.enabled", false);
        defaults.set("node-plane.host", DEFAULT_HOST);
        defaults.set("node-plane.port", DEFAULT_PORT);
        defaults.set("node-plane.transport", "http");
        defaults.set("node-plane.path", DEFAULT_PATH);
        defaults.set("node-plane.node-id", "");
        defaults.set("node-plane.timeout-ms", 2000);
    }

    void configure(Configuration c) {
        enabled = c.getBoolean("node-plane.enabled", false);
        host = c.getString("node-plane.host", DEFAULT_HOST);
        port = c.getInt("node-plane.port", DEFAULT_PORT);
        transport = c.getString("node-plane.transport", "http");
        path = c.getString("node-plane.path", DEFAULT_PATH);
        nodeId = c.getString("node-plane.node-id", "");
        timeoutMs = Math.max(200, c.getInt("node-plane.timeout-ms", 2000));
    }

    /** 启用时在守护线程中上报一次；停用时立即返回。 */
    void reportAsync() {
        if (!enabled) return;
        Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                reportServers();
            }
        }, "HorizonBridge-node-report");
        thread.setDaemon(true);
        thread.start();
    }

    private void reportServers() {
        try {
            JsonObject payload = buildPayload();
            if ("tcp".equalsIgnoreCase(transport)) {
                reportTcp(payload);
            } else {
                reportHttp(payload);
            }
        } catch (Throwable t) {
            plugin.getLogger().warning("节点平面上报未完成：" + t);
        }
    }

    /** 载荷字段为占位定义，待与后端节点管理接口定稿后调整。 */
    private JsonObject buildPayload() {
        JsonObject out = new JsonObject();
        out.addProperty("op", "proxy.servers.report");
        out.addProperty("nodeId", nodeId);
        out.addProperty("proxy", "HorizonBridge");
        out.addProperty("timestamp", System.currentTimeMillis());
        JsonArray servers = new JsonArray();
        for (Map.Entry<String, ServerInfo> entry : plugin.getProxy().getServers().entrySet()) {
            JsonObject one = new JsonObject();
            one.addProperty("name", entry.getKey());
            InetSocketAddress address = entry.getValue().getAddress();
            if (address != null) {
                one.addProperty("host", address.getHostString());
                one.addProperty("port", address.getPort());
            }
            servers.add(one);
        }
        out.add("servers", servers);
        return out;
    }

    private void reportHttp(JsonObject payload) throws Exception {
        URL url = new URL("http://" + host + ":" + port + path);
        HttpURLConnection connection = (HttpURLConnection) url.openConnection();
        try {
            connection.setConnectTimeout(timeoutMs);
            connection.setReadTimeout(timeoutMs);
            connection.setRequestMethod("POST");
            connection.setDoOutput(true);
            connection.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
            OutputStream stream = connection.getOutputStream();
            try {
                stream.write(payload.toString().getBytes(StandardCharsets.UTF_8));
            } finally {
                stream.close();
            }
            int code = connection.getResponseCode();
            plugin.getLogger().info("节点平面上报完成：HTTP " + code
                    + "，子服 " + payload.getAsJsonArray("servers").size() + " 个");
        } finally {
            connection.disconnect();
        }
    }

    private void reportTcp(JsonObject payload) throws Exception {
        Socket socket = new Socket();
        try {
            socket.connect(new InetSocketAddress(host, port), timeoutMs);
            socket.setSoTimeout(timeoutMs);
            PrintWriter writer = new PrintWriter(
                    new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8), true);
            writer.println(payload.toString());
            BufferedReader reader = new BufferedReader(
                    new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            String reply = reader.readLine();
            plugin.getLogger().info("节点平面上报完成：TCP 回执 "
                    + (reply == null ? "空" : reply));
        } finally {
            socket.close();
        }
    }
}
