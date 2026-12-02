# PMIND Chatbot — Llama v1

A document-aware chatbot built with **Java 17, Spring Boot, Spring AI, Ollama (Llama 3.2), and PostgreSQL/pgvector**. The application accepts PDF uploads, extracts page-level text, splits it into chunks, stores embeddings in pgvector, and answers questions using retrieval-augmented generation (RAG).

> This document describes the implementation on the `main` branch. It separates the active HTTP request path from Spring beans that are configured but not currently wired into that path.

## Contents

- [Overview](#overview)
- [Technology stack](#technology-stack)
- [Architecture](#architecture)
- [Project structure](#project-structure)
- [Document ingestion](#document-ingestion)
- [Question answering](#question-answering)
- [Chat configuration and memory](#chat-configuration-and-memory)
- [Running locally](#running-locally)
- [HTTP API](#http-api)
- [Configuration reference](#configuration-reference)
- [Implementation notes and next steps](#implementation-notes-and-next-steps)

## Overview

The application exposes two HTTP operations:

1. **Upload a PDF** through `POST /api/document`. The PDF reader produces page-level documents, a token splitter divides those documents into smaller chunks, and the vector store persists the chunks and their embeddings.
2. **Ask a question** through `GET /api/ask?question=...`. The controller searches pgvector for up to five similar chunks, places the returned text into a prompt, and asks the configured Ollama chat model to generate an answer.

There is no frontend application in the inspected source tree; the application is exposed as a REST API.

## Technology stack

| Area | Technology / setting |
|---|---|
| Language | Java 17 |
| Application framework | Spring Boot 4.2.0 |
| AI integration | Spring AI 2.1.0 |
| Chat model | Ollama, `llama3.2:3b` |
| Embedding model | Ollama, `nomic-embed-text` |
| Vector database | PostgreSQL 16 with pgvector |
| Vector store | Spring AI PGvector starter |
| PDF extraction | Spring AI `PagePdfDocumentReader` |
| Chunking | Spring AI `TokenTextSplitter`, configured to 300 tokens |
| Chat memory | Spring AI `MessageWindowChatMemory` bean, maximum 10 messages |
| Build | Gradle wrapper |
| Local infrastructure | Docker Compose |

Dependencies are declared in `build.gradle`. The build uses the Spring Boot Gradle plugin and imports the Spring AI BOM.

## Architecture

### PDF ingestion path

```text
HTTP client
    |
    | POST /api/document (multipart field: file)
    v
DocumentController
    |
    v
PagePdfDocumentReader
    |  Creates page-level Documents
    v
TokenTextSplitter (chunk size: 300)
    |
    v
VectorStore.add(chunks)
    |
    +--> Ollama embedding model: nomic-embed-text
    |
    v
PostgreSQL + pgvector
    |
    v
vector_store table
```

### Active question-answering path

```text
HTTP client
    |
    | GET /api/ask?question=...
    v
ChatController
    |
    | VectorStore.similaritySearch
    | topK = 5, similarityThreshold = 0.70
    v
PostgreSQL + pgvector
    |
    | Matching Documents
    v
Source prompt assembly
    | Includes text and attempts to include file_name/page_number metadata
    v
ChatClient built in ChatController
    | SYSTEM_BOOK_PROMPT
    v
Ollama chat model (llama3.2:3b)
    |
    v
Plain-text answer
```

The active endpoint is a retrieve-then-generate workflow. It does **not** scan every chunk in a document or book.

## Project structure

```text
.
├── build.gradle
├── settings.gradle
├── compose.yaml
├── gradlew
├── gradlew.bat
├── gradle/
│   └── wrapper/
└── src/
    └── main/
        ├── java/com/ai/chatbot/chatbot_llama/
        │   ├── AIConfig.java
        │   ├── ChatbotLlamaApplication.java
        │   ├── controller/
        │   │   ├── ChatController.java
        │   │   └── DocumentController.java
        │   └── pojo/
        │       └── UploadResult.java
        └── resources/
            └── application.yml
```

### Main classes

| File | Responsibility |
|---|---|
| `ChatbotLlamaApplication.java` | Spring Boot application entry point. |
| `AIConfig.java` | Declares system prompt constants, a chat-memory bean, and a configured `ChatClient` with memory and vector-store advisors. |
| `controller/DocumentController.java` | Handles PDF upload, page extraction, chunking, and vector-store ingestion. |
| `controller/ChatController.java` | Implements `GET /api/ask` with explicit similarity search and source prompt construction. |
| `pojo/UploadResult.java` | Record returned by the upload endpoint. |
| `resources/application.yml` | Ollama, pgvector, and multipart-upload configuration. |

## Document ingestion

The ingestion endpoint is implemented in `DocumentController.upload(...)`.

1. Spring receives a multipart upload under the form field `file`.
2. `PagePdfDocumentReader` reads the uploaded resource and returns page-level `Document` instances.
3. `TokenTextSplitter` splits the page documents using `withChunkSize(300)`.
4. `vectorStore.add(chunks)` stores the chunk content and metadata with embeddings generated through the configured embedding model.
5. The endpoint returns an `UploadResult` containing the original filename, the number of pages, and the number of chunks.

The controller does not explicitly attach or normalize metadata keys in its own code. The chat controller later looks up `file_name` and `page_number`; verify the actual metadata emitted by the PDF reader and splitter before relying on those fields for citations.

The multipart limits in `application.yml` are 20 MB for a file and 20 MB for the whole request.

## Question answering

The active `ChatController.ask(...)` endpoint uses the following retrieval request:

| Search option | Value |
|---|---:|
| Query | User's question |
| Maximum results (`topK`) | 5 |
| Similarity threshold | 0.70 |

The controller then converts each returned document into a `<source>` block containing its `file_name`, `page_number`, and text. These blocks are prepended to the user question before invoking the chat model.

The controller uses the `SYSTEM_BOOK_PROMPT` constant from `AIConfig`. That prompt instructs the model to behave as a book-reading assistant, use retrieved book content, avoid fabricating facts or citations, and acknowledge when the retrieved context is insufficient.

### Retrieval scope

The endpoint searches the shared vector store using the question alone. It does not currently pass a document ID, book ID, user ID, or metadata filter. Consequently, when multiple PDFs have been ingested, results may come from any of them.

A top-five semantic search is suitable for targeted questions, but it does not guarantee that a whole book or chapter has been examined. The prompt itself acknowledges this limitation.

## Chat configuration and memory

`AIConfig` declares:

- `SYSTEM_PROMPT_2`: a concise document-aware assistant prompt.
- `SYSTEM_PROMPT`: a strict source-grounded prompt asking for page and paragraph references.
- `SYSTEM_BOOK_PROMPT`: a more detailed book assistant prompt for book summaries, chapter summaries, questions, takeaways, and retrieval caveats.
- A `ChatMemory` bean backed by `MessageWindowChatMemory`, configured with `maxMessages(10)`.
- A `ChatClient` bean configured with `MessageChatMemoryAdvisor` and `QuestionAnswerAdvisor`.

The configured `ChatClient` bean uses `SYSTEM_PROMPT_2`. Its `QuestionAnswerAdvisor` is configured with `topK(5)` and similarity threshold `0.70`.

### Important wiring distinction

The current `ChatController` constructor accepts a `ChatClient.Builder` and builds a separate client with `SYSTEM_BOOK_PROMPT`. It also injects `VectorStore` and calls `similaritySearch(...)` directly.

Therefore, the active `/api/ask` method does **not** use the `ChatClient` bean declared in `AIConfig`. Its request path does not automatically run that bean's `MessageChatMemoryAdvisor` or `QuestionAnswerAdvisor`. The current endpoint also has no conversation ID parameter.

The repository thus contains advisor-based RAG and memory configuration, but the current controller implements a separate manual retrieval flow. Choose and wire one intended path deliberately to avoid misunderstanding which features are active.

## Running locally

### Prerequisites

- JDK 17.
- Docker with Docker Compose.
- Ollama installed and running.
- The chat model `llama3.2:3b`.
- The embedding model `nomic-embed-text`.

Pull the models:

```bash
ollama pull llama3.2:3b
ollama pull nomic-embed-text
```

Start Ollama (if it is not already running):

```bash
ollama serve
```

### 1. Start PostgreSQL with pgvector

From the repository root:

```bash
docker compose up -d
```

The checked-in `compose.yaml` configures:

| Setting | Value |
|---|---|
| Image | `pgvector/pgvector:pg16` |
| Database | `mydatabase` |
| User | `myuser` |
| Password | `secret` |
| Port | `5432` |

These are development credentials only. Replace them and externalize secrets before using the service beyond local development.

### 2. Run the application

macOS / Linux:

```bash
./gradlew bootRun
```

Windows:

```powershell
.\gradlew.bat bootRun
```

The application uses Spring Boot's web starter. The usual local address is `http://localhost:8080`, unless the server port is overridden.

### 3. Upload a PDF

```bash
curl -X POST "http://localhost:8080/api/document" \
  -F "file=@/path/to/document.pdf"
```

### 4. Ask a question

```bash
curl --get "http://localhost:8080/api/ask" \
  --data-urlencode "question=What is the central theme of this document?"
```

## HTTP API

### Upload PDF

**Endpoint:** `POST /api/document`

**Content type:** `multipart/form-data`

| Field | Type | Required | Description |
|---|---|---|---|
| `file` | File | Yes | PDF file to ingest. |

Example:

```bash
curl -X POST "http://localhost:8080/api/document" \
  -F "file=@book.pdf"
```

Response type: `UploadResult`.

The record currently declares these components:

- `originalFilename`: nullable string.
- `p1`: `Object`, populated with the page count.
- `size`: integer, populated with the chunk count.

The `p1` component name and broad `Object` type are not self-documenting; consider renaming it to `pageCount` and typing it as `int`.

### Ask a question

**Endpoint:** `GET /api/ask`

| Query parameter | Type | Required | Description |
|---|---|---|---|
| `question` | String | Yes | Natural-language question about indexed document content. |

Example:

```bash
curl --get "http://localhost:8080/api/ask" \
  --data-urlencode "question=Summarize the main argument."
```

Response: generated answer as plain text.

The endpoint currently has no explicit document selector or conversation identifier.

## Configuration reference

Configuration is in `src/main/resources/application.yml`.

### Ollama chat model

- Model: `llama3.2:3b`
- Temperature: `0.3`
- Think option: `false`

### Ollama embedding model

- Model: `nomic-embed-text`

### pgvector

| Property | Configured value |
|---|---|
| Schema initialization | `true` |
| Embedding dimensions | `768` |
| Distance | `COSINE_DISTANCE` |
| Table | `vector_store` |
| Schema | `public` |
| Content column | `content` |
| Metadata column | `metadata` |
| Embedding column | `embedding` |

The configured vector dimensions must match the output dimensions of the selected embedding model.

### Multipart limits

- `spring.servlet.multipart.max-file-size: 20MB`
- `spring.servlet.multipart.max-request-size: 20MB`

## Implementation notes and next steps

These are recommendations based on the inspected code, not existing features.

1. **Unify the ChatClient wiring.** Inject the configured `ChatClient` bean if advisor-based memory and RAG are intended to be active, or move explicit retrieval into a dedicated service and configure the controller's client intentionally. Avoid performing the same retrieval both manually and through `QuestionAnswerAdvisor`.
2. **Add conversation identity.** Accept a conversation ID and pass it to the memory advisor. Define how memory is persisted and isolated between conversations.
3. **Add document scoping.** Store a stable document ID and use metadata filters so a question about one book cannot retrieve chunks from unrelated uploads.
4. **Normalize source metadata.** Explicitly attach document ID, original filename, page number, and chunk index to every chunk. Confirm metadata keys used by retrieval and citations.
5. **Implement comprehensive summaries separately.** For whole-book or whole-chapter summaries, select all chunks for the target document/chapter using metadata filters, preserve order, summarize in bounded batches, and combine intermediate summaries. Do not rely on a top-five similarity search for exhaustive coverage.
6. **Validate uploads.** Reject empty or non-PDF files, handle parsing and embedding failures, and return consistent HTTP error responses.
7. **Improve API contracts.** Consider a `POST /api/chat` request DTO with question, document ID, and conversation ID. Return a structured response containing the answer and source references.
8. **Externalize secrets.** Move database credentials out of `compose.yaml` and use environment variables or a secret manager. Add authentication and authorization before exposing document content to multiple users.
9. **Add tests and observability.** The build declares test dependencies, but no test source files appeared in the inspected repository tree. Add controller, ingestion, retrieval, and integration tests; measure retrieval/model latency and error rates without logging document contents.

## Development commands

Build:

```bash
./gradlew build
```

Run tests:

```bash
./gradlew test
```

The Gradle wrapper is included, so a separate Gradle installation is not required.

---

*Documentation reviewed against the repository's `main` branch. Update this file when endpoint behavior, model configuration, or application wiring changes.*
