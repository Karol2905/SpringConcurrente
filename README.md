# MicroSpringBoot v2.0

Servidor web mínimo en Java que implementa un framework IoC (Inversion of Control) con soporte **concurrente** y **apagado elegante (graceful shutdown)**, desplegado en AWS EC2 con Docker.

---

## Descripción

MicroSpringBoot v2.0 mejora la versión original añadiendo:

| Característica | v1.0 | v2.0 |
|---|---|---|
| Manejo de peticiones | Single-threaded | `ThreadPoolExecutor` concurrente |
| Graceful Shutdown | No |  `ShutdownHook` + drain de peticiones activas |
| Endpoint `/status` | No |  JSON con métricas en tiempo real |
| Back-pressure | No | `CallerRunsPolicy` cuando el pool está lleno |
| Docker | No |  Multi-stage Dockerfile + docker-compose |
| Mapas thread-safe | `HashMap` | `ConcurrentHashMap` |


---

## Arquitectura
```
         Cliente HTTP
              │
              ▼
    ┌─────────────────────┐
    │   HttpServer (JDK)  │  ← puerto 8080
    │  (acepta conexiones)│
    └────────┬────────────┘
             │ submit()
             ▼
    ┌──────────────────────────────────────┐
    │         ThreadPoolExecutor           │
    │  core=CPUs×2  max=CPUs×4            │
    │  queue=500    CallerRunsPolicy       │
    │                                      │
    │  worker-0  worker-1  worker-N ...    │
    └────────┬─────────────────────────────┘
             │
             ▼
    ┌─────────────────────┐
    │   handleRequest()   │  ← se ejecuta por hilo
    └──┬──────────────────┘
       │
       ├─► @RestController  →  Method.invoke() + @RequestParam
       ├─► /status          →  JSON métricas en tiempo real
       └─► /static/*        →  archivos estáticos del classpath

    ┌──────────────────────────────────────┐
    │   ShutdownHook  (SIGINT / SIGTERM)   │
    │   1. server.stop(0)                  │
    │   2. executor.shutdown()             │
    │   3. awaitTermination(30 s)          │
    │   4. shutdownNow()  si timeout       │
    └──────────────────────────────────────┘
```

---

## Diseño de clases
```
org.example
├── MicroSpringBoot.java       # Núcleo: IoC + HTTP server + thread pool + shutdown
│     ├── controllerMethods    # ConcurrentHashMap<String, Method>
│     ├── controllerInstances  # ConcurrentHashMap<String, Object>
│     ├── activeRequests       # AtomicInteger — peticiones en vuelo
│     ├── totalRequests        # AtomicInteger — contador total
│     ├── main()               # Bootstrap: scan → executor → server → shutdownHook
│     ├── loadController()     # Carga @RestController por reflexión
│     ├── scanClasspath()      # Escanea org.example buscando @RestController
│     ├── handleRequest()      # Dispatcher HTTP (se ejecuta en worker thread)
│     ├── invokeWithParams()   # Resuelve @RequestParam e invoca el método
│     ├── serveStaticFile()    # Sirve archivos de /static/
│     ├── parseQuery()         # Parsea query string → Map
│     └── sendText/Html/Json() # Helpers de respuesta HTTP
│
├── HelloController.java       # @RestController: /, /hello, /pi
├── GreetingController.java    # @RestController: /greeting?name=
│
├── RestController.java        # @interface – marca clases como controlador REST
├── GetMapping.java            # @interface – mapea GET path → método
├── RequestParam.java          # @interface – inyecta parámetros del query string
│
├── RunTests.java              # Mini framework de pruebas por reflexión
├── Foo.java                   # Clase de prueba con métodos @Test
└── Test.java                  # @interface – marca métodos de test
```

### Flujo del graceful shutdown
```
Ctrl+C / docker stop
        │
        ▼  (SIGINT / SIGTERM)
ShutdownHook thread
        │
        ├─ 1. server.stop(0)        ← deja de aceptar nuevas conexiones
        │
        ├─ 2. executor.shutdown()   ← no acepta nuevas tareas
        │
        ├─ 3. awaitTermination(30s) ← espera que terminen peticiones activas
        │
        └─ 4. shutdownNow()         ← fuerza solo si se supera el timeout
```

---

## Prerrequisitos

- Java 21
- Maven 3.9+
- Docker 24+ y Docker Compose v2

---

## Estructura del proyecto
```
MicroSpringBoot/
├── src/
│   └── main/
│       ├── java/org/example/
│       │   ├── MicroSpringBoot.java
│       │   ├── HelloController.java
│       │   ├── GreetingController.java
│       │   ├── RestController.java
│       │   ├── GetMapping.java
│       │   ├── RequestParam.java
│       │   ├── RunTests.java
│       │   ├── Foo.java
│       │   └── Test.java
│       └── resources/
│           └── static/
│               ├── index.html
│               └── logo.png
├── Dockerfile
├── docker-compose.yml
└── pom.xml
```

---

## Compilación y ejecución

### Sin Docker (local)
```bash
mvn clean package -DskipTests
java -jar target/microspringboot.jar
```

### Con Docker Compose (recomendado)
```bash
# Construir y levantar
docker compose up --build

# En segundo plano
docker compose up --build -d

# Ver logs en tiempo real
docker compose logs -f

# Apagar con graceful shutdown (espera hasta 30 s)
docker compose down
```

### Construir imagen manualmente
```bash
docker build -t microspringboot:2.0 .
docker run -p 8080:8080 --rm microspringboot:2.0
```

---

## Endpoints disponibles

| Método | URL | Descripción |
|--------|-----|-------------|
| GET | `http://localhost:8080/` | Saludo raíz |
| GET | `http://localhost:8080/hello` | Hello + nombre del worker thread |
| GET | `http://localhost:8080/pi` | Valor de PI |
| GET | `http://localhost:8080/greeting` | Saludo (World por defecto) |
| GET | `http://localhost:8080/greeting?name=Karol` | Saludo personalizado |
| GET | `http://localhost:8080/status` | Métricas del servidor en JSON |
| GET | `http://localhost:8080/index.html` | Página HTML estática |
| GET | `http://localhost:8080/logo.png` | Imagen PNG estática |


---

## Cómo funciona la concurrencia

El servidor usa un `ThreadPoolExecutor` configurado así:

- `corePoolSize = CPUs × 2` — hilos siempre activos
- `maxPoolSize = CPUs × 4` — máximo de hilos bajo carga alta
- `LinkedBlockingQueue(500)` — buffer de hasta 500 peticiones pendientes
- `CallerRunsPolicy` — si el pool y la cola están llenos, el hilo aceptador ejecuta la tarea él mismo (back-pressure natural, sin rechazar peticiones)
- `ConcurrentHashMap` — registro de rutas thread-safe sin bloqueos globales
- `AtomicInteger` — contadores de peticiones sin race conditions


---

## Cómo funciona el graceful shutdown

1. `Runtime.getRuntime().addShutdownHook(...)` registra un hilo que se activa con `SIGINT`/`SIGTERM`
2. `server.stop(0)` — deja de aceptar nuevas conexiones de inmediato
3. `executor.shutdown()` — no acepta nuevas tareas pero termina las que están en curso
4. `executor.awaitTermination(30s)` — espera hasta 30 segundos a que todos los hilos terminen
5. Si se agota el tiempo → `executor.shutdownNow()` interrumpe los hilos restantes
6. `docker-compose.yml` define `stop_grace_period: 30s` para que Docker respete este tiempo antes de forzar `SIGKILL`

---


## Evidencia del despliegue


> **Página estática `/index.html` desde AWS**
![Index](images/index.png)


---
