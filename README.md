# RAG Java Spring AI — Day 1 to Day 7

Java Spring AI RAG over ISB docs in `D:\ISB-New`.
Same ingest as Python: 600-char chunks, 100 overlap, clean whitespace.
One Chroma DB, only collection name changes per day: `day-1` through `day-6`.

| Day | What it does |
| --- | --- |
| Day 1 | Hybrid + Rerank — Chroma + BM25, Nemotron rerank 8B, LLM 550B, cite `[Source 1]` |
| Day 2 | Query Rewrite + HyDE — 2 rewrites + HyDE doc, merge ~80 to ~50 unique |
| Day 3 | Corrective RAG — LLM checks docs, auto-rewrite and re-search, not just give up |
| Day 4 | Eval + History — `chat_history`, corrective with meta, attempts, relevant count |
| Day 5 | Agentic RAG — router `greeting / follow_up / needs_docs`, memory last 3 chats, max 5 steps |
| Day 6 | Production RAG — guardrails, semantic cache, observability, fallback |
| Day 7 | Final evaluation across Day 1–6, plus Docker deployment |

## Stack

- Java 21, Spring Boot 3.4.1, Spring AI 1.0.3
- Embeddings: NVIDIA `nvidia/nemotron-3.5-embed-8b`, 4096-dim native truncated to 1024
- Reranker: NVIDIA `nvidia/nemotron-3.5-rerank-8b` — do NOT use retired `llama-3.2-nemoretriever-500m-rerank-v2` or `llama-nemotron-rerank-1b-v2`, they return 410 Gone
- LLM: NVIDIA `nvidia/nemotron-3-ultra-550b-a55b` via OpenAI-compatible API, `temperature=0`
- Vector DB: ChromaDB **1.x** (Rust frontend) — see below, do NOT use 0.5.23
- Docs: `D:\ISB-New` (recursive, relative path stored as `Week1/file.pdf`)

## Prerequisites

- Java 21 — check with `java -version`
- Maven — check with `mvn -version`
- Python 3.11 on `D:\Python311` for Chroma server
- Main Python venv for Chroma 1.x: `D:\rag_project\venv` (has `chromadb` 1.x)
- `D:\ISB-New` with PDFs
- `.env` / `application.properties` with `NVIDIA_API_KEY` — never paste the real key in chat, use `os.getenv("NVIDIA_API_KEY")` in Python and `${NVIDIA_API_KEY}` in Spring

Project folder in these examples:

```
D:\rag_java_spring_ai_cloud_embedding
```

## Why Chroma 1.x, not 0.5.23

Spring AI 1.0.3 is a **v2 client**. It calls:

```
POST /api/v2/tenants/.../databases/.../collections/{UUID}/upsert
```

- Chroma 0.5.23 only has v1 routes -> every upsert returns `404 {"detail":"Not Found"}`
- Chroma 1.x has v2 routes -> works, but requires UUID, not collection name. Spring AI 1.0.0 passed the name as ID -> `400 Collection ID is not a valid UUIDv4`. Fixed in 1.0.3 + `afterPropertiesSet()` in `IngestService.java`.
- Chroma 1.x Rust frontend only speaks HTTP/1.1. Java default negotiates HTTP/2 -> `Invalid HTTP request`. Fixed in `AiConfig.java` by forcing `HttpClient.Version.HTTP_1_1`.

Do not use the old venv `D:\chroma0523` (0.5.23) for this Java service. Keep it only if you need it for something else.

## 1. Start ChromaDB (Window 1 — keep open)

Use the **main venv**, not `chroma0523`.

```powershell
D:\venv\Scripts\Activate.ps1
chroma run --host 127.0.0.1 --port 8000 --path "D:\rag_java_spring_ai_cloud_embedding\chroma_db_1x"
```

Wait for:

```
Frontend server listening on address, addr: 127.0.0.1:8000
Application startup complete
```

That `rust/frontend` line proves it is 1.x. If you see Python `Uvicorn`, you are in the wrong venv.

Check it is up in a new window:

```powershell
curl http://127.0.0.1:8000/api/v2/version
curl http://127.0.0.1:8000/api/v2/tenants/default_tenant/databases/default_database/collections
```

Pass: version returns a number, collections returns `[]` or a list, not 404.

If port 8000 is busy:

```powershell
netstat -ano | findstr :8000
```

`TIME_WAIT` is NOT a listener, it is an old closed connection fading away. Ignore it. `LISTENING` means a server is still running — stop it with `Ctrl + C` in its window, or `taskkill /PID <PID> /F`.

## 2. Pre-create collections (Window 2 — one time)

Chroma 1.x + Spring AI needs real UUIDs. Pre-creating avoids the UUID bug.

```powershell
D:\venv\Scripts\Activate.ps1
python -c "import chromadb; c=chromadb.HttpClient(host='127.0.0.1', port=8000); [print(c.get_or_create_collection(n).id, n) for n in ['day-1','day-2','day-3','day-4','day-5','day-6']]"
```

Pass: prints 6 UUIDs, one per collection.

To delete a partial collection and start clean (e.g. after a 422 crash on day-5):

```powershell
D:\venv\Scripts\Activate.ps1
python -c "import chromadb; c=chromadb.HttpClient(host='127.0.0.1', port=8000); c.delete_collection('day-5'); print(c.get_or_create_collection('day-5').id, 'day-5 recreated empty')"
```

Do NOT delete the `chroma_db_1x` folder while Chroma is running — it is locked. Stop Chroma first, then rename/delete.

## 3. Start Spring (Window 3)

```powershell
cd D:\rag_java_spring_ai_cloud_embedding
mvn spring-boot:run
```

Wait for:

```
Tomcat started on port 8080
```

Check health:

```powershell
curl http://localhost:8080/health
```

Pass: `{"status":"UP","service":"rag-java-spring-ai day1-day7"}`

## 4. React Chat UI

The Chat UI is a single-page React app that calls the API above.

### Option A — Served from Spring (same origin, no CORS needed)

```
src\main\resources\static\index.html   <- Chat UI here
```

```powershell
mkdir src\main\resources\static
# Save the Chat UI artifact as src\main\resources\static\index.html
mvn spring-boot:run
```

Open:

```
http://localhost:8080/
```

Backend URL in the UI stays `http://localhost:8080`.

### Option B — Run UI separately (needs CORS)

Add `src/main/java/com/rag/config/CorsConfig.java` (allowedOriginPatterns `*`), restart Spring, then open the UI artifact on its own URL and set Backend URL to `http://localhost:8080`.

To build the final jar with UI inside:

```powershell
mvn clean package
java -jar target\rag-java-spring-ai-0.0.1-SNAPSHOT.jar
```

The jar contains both UI at `/` and API endpoints through `/day7/eval`.

## 5. API

Base URL: `http://localhost:8080`

| Endpoint | Body | Returns |
| --- | --- | --- |
| `POST /day1/ask` | `{"question":"..."}` | `{answer, sources, relevantCount, attempts, route, status}` |
| `POST /day2/ask` | `{"question":"..."}` | same |
| `POST /day3/ask` | `{"question":"..."}` | same |
| `POST /day4/ask` | `{"question":"..."}` | same, with `relevantCount`, `attempts`, `route` |
| `POST /day5/ask` | `{"question":"..."}` | same, with `route` = `greeting` / `follow_up` / `needs_docs` |
| `POST /day6/ask` | `{"question":"..."}` | same, with Day 6 guardrail/cache metadata |
| `GET /day6/metrics` | — | Day 6 request and cache metrics |
| `GET /day7/eval` | — | Evaluation summary/results for Day 1–6 |
| `POST /eval` | — | eval results map |
| `GET /health` | — | service health and supported day range |
| `POST /day6/sync` | — | Sync source documents once, then copy vectors to all collections |
| `GET /day6/sync-status` | — | Ingestion manifest status |
| `GET /day6/collections` | — | Chroma chunk counts by collection |

The assignment workflow starts with `POST /api/assignment/start` (multipart form), polls `GET /api/assignment/status/{jobId}`, then retrieves the draft, audit, or generated file from the corresponding `/api/assignment/.../{jobId}` endpoint. Optional rubric and template files are supported.

Destructive `POST /day6/resync` and `/day6/resync-single/{collection}` operations are disabled by default. Set `RAG_SYNC_ALLOW_DESTRUCTIVE=true` only when intentionally rebuilding collections.

Example (PowerShell):

```powershell
$body = @{question="what chinese did in AI or alibaba"} | ConvertTo-Json
Invoke-RestMethod -Uri http://localhost:8080/day5/ask -Method Post -ContentType "application/json" -Body $body
```

## Docker deployment

Set `NVIDIA_API_KEY` in the shell environment, and optionally set `RAG_DOCS_PATH` to the host folder containing PDFs. The document path defaults to `./docs` and is mounted read-only in the API container.

```powershell
$env:NVIDIA_API_KEY = "<your NVIDIA API key>"
$env:RAG_DOCS_PATH = "D:/ISB-New"
docker compose -f docker-compose.yml up --build
```

The API is available at `http://localhost:8080`, and Chroma at `http://localhost:8000`. The Day 7 UI runs `GET /day7/eval`, which executes the final evaluation across Days 1–6.

The API has no authentication; do not expose it to untrusted networks.

## 6. Test Day 5 — pass criteria

Run in order in the Chat UI or with `curl` / PowerShell:

1. `Hi`
   - Pass: greeting, no search, no `[Source 1]` needed
2. `what chinese did in AI or alibaba`
   - Pass: answer from Yongqianbao / ISB docs, with `[Source 1]`, route `needs_docs`
3. `tell me more`
   - Pass: follow-up uses memory of previous question, route `follow_up`
4. `xyzabc not in docs`
   - Pass: says `I don't have this info in your docs.`, route `needs_docs`

Day 1-4 test:

```powershell
$body = @{question="what chinese did in AI or alibaba"} | ConvertTo-Json
Invoke-RestMethod -Uri http://localhost:8080/day1/ask -Method Post -ContentType "application/json" -Body $body
Invoke-RestMethod -Uri http://localhost:8080/day2/ask -Method Post -ContentType "application/json" -Body $body
Invoke-RestMethod -Uri http://localhost:8080/day3/ask -Method Post -ContentType "application/json" -Body $body
Invoke-RestMethod -Uri http://localhost:8080/day4/ask -Method Post -ContentType "application/json" -Body $body
```

## Troubleshooting

| Error | Cause | Fix |
| --- | --- | --- |
| `404 {"detail":"Not Found"}` on upsert | Chroma 0.5.23 has no v2 routes | Stop 0.5.23, start Chroma 1.x from `D:\rag_project\venv`, see Section 1 |
| `400 Collection ID is not a valid UUIDv4` | Spring AI 1.0.0 passed name as ID, or `afterPropertiesSet()` not called | Use Spring AI `1.0.3` in `pom.xml`, call `store.afterPropertiesSet()` in `IngestService.java` |
| `Invalid HTTP request` / Chroma closes connection | Java negotiated HTTP/2, Chroma Rust only HTTP/1.1 | `AiConfig.java` forces `HttpClient.Version.HTTP_1_1` |
| `422 input rejected by content safety screening` | One chunk in a batch of 10 flagged by NVIDIA safety | `NvidiaEmbeddingModel.java` splits batch to singles on 422, gives bad chunk a zero vector, saves other 9. Do NOT retry same batch. Delete partial collection and re-ingest, see Section 2 |
| `Access denied` on `Rename-Item chroma_db` | Chroma still running, SQLite file locked | `Ctrl + C` in Chroma + Spring windows, check `netstat -ano \| findstr :8000` is empty, then rename |
| `Comparison method violates its general contract!` during PDF ingest | PDF layout sorting can fail on malformed text-position order | Ingestion uses PDFBox `PDFTextStripper` without layout sorting |
| CORS error in browser | UI on different origin, no CORS config | Add `CorsConfig.java` OR serve UI from `src/main/resources/static/` (Option A) |
| Probe says `already in Chroma, skipping ingest` but DB is partial | Probe only checks if any doc exists | Delete that collection and re-ingest, see Section 2 |

## Folder layout

```
D:\Projects\Visual-Studio-Workspace\rag_java_spring_ai_cloud_embedding\
  pom.xml                                  # spring-ai.version = 1.0.3
  src\main\java\com\rag\
    config\AiConfig.java                   # HTTP/1.1 + ChromaApi 3-arg constructor
    config\CorsConfig.java                 # CORS for separate UI (Option B)
    controller\RagController.java          # /day1/ask ... /day6/ask, /day7/eval, /eval, /health
    dto\AskRequest.java / AskResponse.java
    service\IngestService.java             # getOrCreateStore + afterPropertiesSet + 600/100 chunks
    service\NvidiaEmbeddingModel.java      # nemotron-3.5-embed-8b, 422 split-to-singles
    service\Day1Service.java ... Day6Service.java, Day7EvalService.java
  src\main\resources\
    application.properties                 # NVIDIA_API_KEY, docs dir, Chroma host/port
    static\index.html                      # React Chat UI (Option A)
  chroma_db_1x\                            # Chroma 1.x data, do NOT commit, do NOT use for 0.5.23
  chroma_db_backup_chroma1x_2\             # Old 1.x backup, if present
```

## Notes

- Always CPU-only for local models in Python. Java uses NVIDIA API, no local GPU needed.
- First run of each day ingests all PDFs in `D:\ISB-New` into that day's collection. It takes a few minutes (Batch 1... Batch 130...). Do not stop it mid-ingest unless it crashes on 422 — then delete that collection and restart.
- Do not mix Chroma folders: `chroma_db_1x` is for 1.x only. `chroma_db` / `chroma_db_0523` are old 0.5.23 data.
