# Stooges Multi-Service Architecture (v2.0)

Each service is **completely independent** with its own `pom.xml`:

| Service | Folder | Port |
| :--- | :--- | :--- |
| **Live Board (Orchestrator + UI)** | `live-board/` | `8080` |
| **Macro Agent** | `agent-macro/` | `8081` |
| **Fundamentals Agent** | `agent-fundamentals/` | `8082` |
| **Quant Agent** | `agent-quant/` | `8083` |

## Run Each Service Independently
In separate terminals:
```bash
cd agent-macro && mvn spring-boot:run
cd agent-fundamentals && mvn spring-boot:run
cd agent-quant && mvn spring-boot:run
cd live-board && mvn spring-boot:run
```
Then open `http://localhost:8080`.
