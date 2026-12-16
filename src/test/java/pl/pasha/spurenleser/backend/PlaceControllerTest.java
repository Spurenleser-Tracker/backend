package pl.pasha.spurenleser.backend;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

class PlaceControllerTest {
    private static MockHttpServletRequest input(String json) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setContentType("application/json");
        request.setContent(json.getBytes(StandardCharsets.UTF_8));
        return request;
    }

    @Test
    void searchesOnceAndUsesOnlyAddressFromReverseResult() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicInteger calls = new AtomicInteger();
        server.createContext("/", exchange -> {
            calls.incrementAndGet();
            String row = "{\"display_name\":\"Main Street\",\"lat\":\"51.2\",\"lon\":\"1.3\"}";
            String text = exchange.getRequestURI().getPath().equals("/reverse") ? row : "[" + row + "]";
            byte[] data = text.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, data.length);
            exchange.getResponseBody().write(data);
            exchange.close();
        });
        server.start();
        try {
            PlaceController controller = new PlaceController(mock(Store.class), mock(AuthService.class),
                    "http://127.0.0.1:" + server.getAddress().getPort());
            String query = "{\"address\":\"Main Street\"}";
            Object results = controller.search(input(query)).getBody();
            assertTrue(results.toString().contains("Main Street"));
            assertEquals(results, controller.search(input(query)).getBody());
            assertEquals(Map.of("address", "Main Street"),
                    controller.reverse(input("{\"latitude\":51,\"longitude\":1}")).getBody());
            assertEquals(2, calls.get());
        } finally {
            server.stop(0);
        }
    }
}
