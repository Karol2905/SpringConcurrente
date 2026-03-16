package org.example;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.*;
import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

public class MicroSpringBoot {

    public static final Map<String, Method> controllerMethods  = new ConcurrentHashMap<>();
    public static final Map<String, Object> controllerInstances = new ConcurrentHashMap<>();

    private static final int PORT             = 8080;
    private static final int THREAD_POOL_SIZE = Runtime.getRuntime().availableProcessors() * 2;
    private static final int SHUTDOWN_TIMEOUT = 30;

    private static final AtomicInteger activeRequests = new AtomicInteger(0);
    private static final AtomicInteger totalRequests  = new AtomicInteger(0);

    public static void main(String[] args) throws Exception {

        System.out.printf("Thread pool size: %d%n%n", THREAD_POOL_SIZE);

        if (args.length > 0) loadController(args[0]);
        loadController("org.example.HelloController");
        loadController("org.example.MathController");

        System.out.println("\nRegistered routes:");
        controllerMethods.forEach((path, method) ->
                System.out.printf("  GET %-25s -> %s.%s%n",
                        path,
                        method.getDeclaringClass().getSimpleName(),
                        method.getName()));

        ExecutorService executor = new ThreadPoolExecutor(
                THREAD_POOL_SIZE,
                THREAD_POOL_SIZE * 2,
                60L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(500),
                new ThreadFactory() {
                    private final AtomicInteger count = new AtomicInteger(0);
                    @Override public Thread newThread(Runnable r) {
                        Thread t = new Thread(r, "worker-" + count.getAndIncrement());
                        t.setDaemon(true);
                        return t;
                    }
                },
                new ThreadPoolExecutor.CallerRunsPolicy()
        );

        HttpServer server = HttpServer.create(new InetSocketAddress(PORT), 128);
        server.createContext("/", exchange -> {
            activeRequests.incrementAndGet();
            totalRequests.incrementAndGet();
            executor.submit(() -> {
                try {
                    handleRequest(exchange);
                } catch (IOException e) {
                    // Silencia "tubería rota" / "broken pipe" / "connection reset"
                    // Son normales: el navegador cierra la conexión antes de leer (ej. favicon)
                    String msg = e.getMessage() != null ? e.getMessage().toLowerCase() : "";
                    if (!msg.contains("tubería rota") &&
                            !msg.contains("broken pipe")  &&
                            !msg.contains("connection reset")) {
                        System.err.println("IO error: " + e.getMessage());
                    }
                } catch (Exception e) {
                    System.err.println("Unhandled error: " + e.getMessage());
                } finally {
                    activeRequests.decrementAndGet();
                }
            });
        });
        server.setExecutor(null);

        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            System.out.println("\n[Shutdown] Signal received — starting graceful shutdown...");

            server.stop(0);
            System.out.println("[Shutdown] HTTP server stopped accepting connections.");

            executor.shutdown();
            try {
                if (!executor.awaitTermination(SHUTDOWN_TIMEOUT, TimeUnit.SECONDS)) {
                    System.err.printf("[Shutdown] Timeout (%ds) — forcing shutdown. " +
                            "Active requests: %d%n", SHUTDOWN_TIMEOUT, activeRequests.get());
                    executor.shutdownNow();
                } else {
                    System.out.println("[Shutdown] All requests completed.");
                }
            } catch (InterruptedException e) {
                executor.shutdownNow();
                Thread.currentThread().interrupt();
            }

            System.out.printf("[Shutdown] Total requests served: %d%n", totalRequests.get());
            System.out.println("[Shutdown] Goodbye! ");
        }, "shutdown-hook"));

        server.start();
      
        System.out.println("Press Ctrl+C to stop gracefully.\n");
    }

    private static void loadController(String className) {
        Class<?> c;
        try {
            c = Class.forName(className);
        } catch (ClassNotFoundException e) {
            System.err.println("Class not found: " + className);
            return;
        }
        if (!c.isAnnotationPresent(RestController.class)) return;

        Object instance = null;
        try { instance = c.getDeclaredConstructor().newInstance(); } catch (Exception ignored) {}

        for (Method m : c.getDeclaredMethods()) {
            if (m.isAnnotationPresent(GetMapping.class)) {
                String path = m.getAnnotation(GetMapping.class).value();
                controllerMethods.putIfAbsent(path, m);
                controllerInstances.putIfAbsent(path, instance);
            }
        }
    }

    private static List<Class<?>> scanClasspath(String packageName) {
        List<Class<?>> result = new ArrayList<>();
        String packagePath = packageName.replace('.', '/');
        try {
            Enumeration<java.net.URL> resources =
                    Thread.currentThread().getContextClassLoader().getResources(packagePath);
            while (resources.hasMoreElements()) {
                java.net.URL url = resources.nextElement();
                File dir = new File(url.toURI());
                if (dir.isDirectory()) {
                    for (File f : Objects.requireNonNull(dir.listFiles())) {
                        if (!f.getName().endsWith(".class")) continue;
                        String name = packageName + "." + f.getName().replace(".class", "");
                        try {
                            Class<?> cls = Class.forName(name);
                            if (cls.isAnnotationPresent(RestController.class)) {
                                result.add(cls);
                                System.out.println("  Found @RestController: " + name);
                            }
                        } catch (ClassNotFoundException | NoClassDefFoundError ignored) {}
                    }
                }
            }
        } catch (Exception e) {
            System.err.println("Scan error: " + e.getMessage());
        }
        return result;
    }

    private static void handleRequest(HttpExchange exchange) throws IOException {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendText(exchange, 405, "Method Not Allowed");
            return;
        }

        URI uri      = exchange.getRequestURI();
        String path  = uri.getPath();
        String query = uri.getRawQuery();

        System.out.printf("[%s] %s %s%n",
                Thread.currentThread().getName(),
                exchange.getRequestMethod(), path);

        if (controllerMethods.containsKey(path)) {
            try {
                Method m      = controllerMethods.get(path);
                Object bean   = controllerInstances.get(path);
                Object result = invokeWithParams(m, bean, parseQuery(query));
                sendText(exchange, 200, result != null ? result.toString() : "");
            } catch (Exception e) {
                sendText(exchange, 500, "Internal Server Error: " + e.getMessage());
            }
            return;
        }

        if ("/status".equals(path)) {
            String json = String.format(
                    "{\"status\":\"UP\",\"activeRequests\":%d,\"totalRequests\":%d,\"threads\":%d}",
                    activeRequests.get(), totalRequests.get(), THREAD_POOL_SIZE);
            sendJson(exchange, 200, json);
            return;
        }

        if (serveStaticFile(path, exchange)) return;

        sendHtml(exchange, 404,
                "<html><body><h1>404 – Not Found</h1><p>" + path + "</p></body></html>");
    }

    private static Object invokeWithParams(Method m, Object instance,
                                           Map<String, String> queryParams) throws Exception {
        Parameter[] params   = m.getParameters();
        Object[]    callArgs = new Object[params.length];
        for (int i = 0; i < params.length; i++) {
            if (params[i].isAnnotationPresent(RequestParam.class)) {
                RequestParam rp = params[i].getAnnotation(RequestParam.class);
                String val = queryParams.getOrDefault(rp.value(),
                        rp.defaultValue().isEmpty() ? null : rp.defaultValue());
                callArgs[i] = val;
            }
        }
        return m.invoke(instance, callArgs);
    }

    private static boolean serveStaticFile(String path, HttpExchange exchange) throws IOException {
        if (path.equals("/")) path = "/index.html";

        if (path.contains("..")) {
            sendText(exchange, 403, "Forbidden");
            return true;
        }

        InputStream is = MicroSpringBoot.class.getResourceAsStream("/static" + path);

        if (is == null) return false;

        byte[] bytes = is.readAllBytes();
        is.close();

        exchange.getResponseHeaders().set("Content-Type", contentType(path));
        exchange.sendResponseHeaders(200, bytes.length);

        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
        return true;
    }

    private static String contentType(String path) {
        if (path.endsWith(".html")) return "text/html; charset=utf-8";
        if (path.endsWith(".png"))  return "image/png";
        if (path.endsWith(".jpg") || path.endsWith(".jpeg")) return "image/jpeg";
        if (path.endsWith(".css"))  return "text/css";
        if (path.endsWith(".js"))   return "application/javascript";
        if (path.endsWith(".json")) return "application/json";
        return "application/octet-stream";
    }

    private static void sendText(HttpExchange ex, int code, String body) throws IOException {
        byte[] b = body.getBytes("UTF-8");
        ex.getResponseHeaders().set("Content-Type", "text/plain; charset=utf-8");
        ex.sendResponseHeaders(code, b.length);
        try (OutputStream os = ex.getResponseBody()) { os.write(b); }
    }

    private static void sendHtml(HttpExchange ex, int code, String body) throws IOException {
        byte[] b = body.getBytes("UTF-8");
        ex.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
        ex.sendResponseHeaders(code, b.length);
        try (OutputStream os = ex.getResponseBody()) { os.write(b); }
    }

    private static void sendJson(HttpExchange ex, int code, String body) throws IOException {
        byte[] b = body.getBytes("UTF-8");
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        ex.sendResponseHeaders(code, b.length);
        try (OutputStream os = ex.getResponseBody()) { os.write(b); }
    }

    private static Map<String, String> parseQuery(String query) {
        Map<String, String> map = new LinkedHashMap<>();
        if (query == null || query.isBlank()) return map;
        for (String pair : query.split("&")) {
            String[] kv = pair.split("=", 2);
            try {
                map.put(java.net.URLDecoder.decode(kv[0], "UTF-8"),
                        kv.length > 1 ? java.net.URLDecoder.decode(kv[1], "UTF-8") : "");
            } catch (Exception ignored) {}
        }
        return map;
    }
}