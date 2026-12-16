package ru.rainedev.raine.browser;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import ru.rainedev.raine.tools.TelegramTools;

class BrowserCommandsTest {
    @Test
    void blankTabDoesNotKeepThePreviousAddressInMemory() throws Exception {
        var json = new ObjectMapper();
        try (var server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
             var bridge = CamoufoxBridge.connect(server.getLocalPort());
             var peer = server.accept()) {
            assertNotNull(bridge);
            peer.getOutputStream().write("""
                    {"ok":true}
                    {"ok":true,"pages":[{"url":"https://example.org/","current":true}]}
                    {"ok":true}
                    {"ok":true,"pages":[{"url":"about:blank","current":true}]}
                    """.getBytes(StandardCharsets.UTF_8));
            var tools = new TelegramTools(null, null, null, null, null);
            tools.camoufox(bridge);
            var tabs = tools.camoufoxTools().stream().filter(tool -> tool.name().equals("camoufox_tabs"))
                    .findFirst().orElseThrow();
            tabs.call(json.createObjectNode().put("action", "switch").put("index", 0));
            assertTrue(tools.browserContext().contains("https://example.org/"));
            tabs.call(json.createObjectNode().put("action", "close"));
            assertEquals("", tools.browserContext());
        }
    }

    @Test
    void dropdownAndTabCommandsPreserveIntentOnTheWire() throws Exception {
        var json = new ObjectMapper();
        try (var server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
             var bridge = CamoufoxBridge.connect(server.getLocalPort());
             var peer = server.accept()) {
            assertNotNull(bridge);
            peer.setSoTimeout(2000);
            var input = new java.io.BufferedReader(new java.io.InputStreamReader(
                    peer.getInputStream(), StandardCharsets.UTF_8));
            // Заранее готовим ответы локального моста. Ошибочные команды не должны занять ни одной строки.
            peer.getOutputStream().write("""
                    {"ok":true}
                    {"ok":true,"pages":[{"title":"A","current":false},{"title":"B","current":true}]}
                    """.getBytes(StandardCharsets.UTF_8));
            var tools = new TelegramTools(null, null, null, null, null);
            tools.camoufox(bridge);
            var commands = tools.camoufoxTools().stream().collect(
                    java.util.stream.Collectors.toMap(t -> t.name(), t -> t));
            var dropdown = commands.get("camoufox_select");
            var selector = json.createObjectNode().put("selector", "select");
            assertThrows(IllegalArgumentException.class, () -> dropdown.call(selector));
            assertThrows(IllegalArgumentException.class, () -> dropdown.call(selector.deepCopy().put("index", -1)));
            assertThrows(IllegalArgumentException.class, () -> dropdown.call(
                    selector.deepCopy().put("index", 0).put("value", "x")));
            var invalid = json.createObjectNode().put("action", "oops");
            assertThrows(IllegalArgumentException.class, () -> commands.get("camoufox_press").call(invalid));
            assertThrows(IllegalArgumentException.class, () -> commands.get("camoufox_tabs").call(invalid));
            assertTrue(bridge.download(-1, -1, "px", "page", "", "", 1).startsWith("Ошибка"));
            assertTrue(dropdown.call(selector.put("value", "")).contains("выбран"));
            var request = json.readTree(input.readLine());
            assertEquals("select", request.path("action").asText());
            assertEquals("", request.required("value").textValue());
            assertFalse(request.has("index"));
            assertTrue(bridge.tabs().contains("1: [текущая] B"));
            assertEquals("tabs", json.readTree(input.readLine()).path("action").asText());
        }
    }

    @Test void noActionIsReportedSuccessfulWithoutAnAcknowledgement() throws Exception {
        try (var server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
             var bridge = CamoufoxBridge.connect(server.getLocalPort());
             var peer = server.accept()) {
            assertNotNull(bridge);
            peer.getOutputStream().write("""
                    {}
                    {"ok":false}
                    {"ok":true,"action":"tabs"}
                    {"ok":"true"}
                    {"ok":true,"action":"tab_close"}
                    """.getBytes(StandardCharsets.UTF_8));
            for (int i = 0; i < 4; i++) {
                String result = bridge.closeTabAt(2);
                assertTrue(result.startsWith("Ошибка"), result);
            }
            assertEquals("Вкладка закрыта.", bridge.closeTabAt(2));
        }
    }
}
