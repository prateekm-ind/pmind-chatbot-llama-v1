# PMIND Chatbot — Llama v1

A document-aware conversational chatbot built with **Spring Boot**, **Spring AI**, **Ollama**, **Llama 3.2**, and **PostgreSQL/pgvector**. It ingests PDF files, converts their contents into vector embeddings, stores the resulting chunks, and answers user questions using retrieval-augmented generation (RAG).

> **Project status:** This README describes the implementation currently present in the repository. It distinguishes implemented behavior from ideas and limitations that should be addressed in later iterations.

## Table of contents

- [Overview](#overview)
- [Technology stack](#technology-stack)
- [Architecture](#architecture)
- [Repository structure](#repository-structure)
- [How document ingestion works](#how-document-ingestion-works)
- [How question answering works](#how-question-answering-works)
- [Conversation memory and RAG configuration](#conversation-memory-and-rag-configuration)
- [Prerequisites](#prerequisites)
- [Running the application](#running-the-application)
- [API reference](#api-reference)
- [Configuration](#configuration)
- [Current limitations and recommended improvements](#current-limitations-and-recommended-improvements)
- [Development](#development)

## Overview

This application allows a user to upload a PDF and ask natural-language questions about its contents.

At a high level, it has two flows:

1. **Ingestion:** read a PDF page by page, split the extracted text into smaller documents, generate embeddings through the configured embedding model, and persist those documents in pgvector.
2. **Question answering:** retrieve relevant chunks from the vector store, add them to an LLM prompt, and generate an answer. The Spring AI chat client is also configured with a conversation-memory advisor and a vector-store question-answer advisor.

The repository currently exposes a simple HTTP API. It does not contain a frontend application.

## Technology stack

| Component | Technology | Configuration in this repository |
|---|---|---|
| Language | Java | Java toolchain 17 |
| Application framework | Spring Boot | 4.2.0 |
| AI integration | Spring AI | 2.1.0 |
| Chat model | Ollama | `llama3.2:3b` |
| Embedding model | Ollama | `nomic-embed-text` |
| Vector database | PostgreSQL + pgvector | PostgreSQL 16 image with pgvector |
| Vector retrieval | Spring AI VectorStore | pgvector, cosine distance |
| PDF parsing | Spring AI PDF reader | `PagePdfDocumentReader` |
| Text splitting | Spring AI | `TokenTextSplitter` |
| Conversation memory | Spring AI | `MessageWindowChatMemory` |
| Build | Gradle | Gradle wrapper |

## Architecture

### Ingestion flow

```text
Client
  |
  | POST /api/document (multipart PDF)
  v
DocumentController
  |
  v
PagePdfDocumentReader
  |  Extracts one Document per PDF page
  v
TokenTextSplitter
  |  Splits page documents into smaller chunks
  v
VectorStore.add(chunks)
  |
  +--> Ollama embedding model (nomic-embed-text)
  |
  v
PostgreSQL + pgvector
     vector_store
```

The configured chunk size is 300 tokens. Each chunk is stored in the vector store with its text, embedding, and metadata supplied by the document-processing pipeline.

### Question-answering flow

The repository currently contains **two distinct question-answering paths**:

- `ChatController` performs retrieval explicitly with `VectorStore.similaritySearch(...)`, constructs a source-augmented prompt, and calls a locally built `ChatClient`.
- `AIConfig` declares a `ChatClient` with `MessageChatMemoryAdvisor` and `QuestionAnswerAdvisor` as default advisors. This client configuration is available for injection elsewhere, but the current `ChatController` builds its own client from `ChatClient.Builder` and does not inject the configured `ChatClient` bean.

The active `/api/ask` flow is therefore:

```text
Client
  |
  | GET /api/ask?question=...
  v
ChatController
  |
  | similaritySearch(query, topK=5, threshold=0.7)
  v
PostgreSQL + pgvector
  |
  | up to five matching Documents
  v
Source prompt construction
  | includes file_name and page_number metadata when available
  v
ChatClient + SYSTEM_BOOK_PROMPT
  |
  v
Ollama / Llama 3.2 (3B)
  |
  v
Generated answer
```

This is a conventional retrieve-then-generate pipeline: the application retrieves a limited set of semantically relevant chunks and places them in the prompt as source material. It is not a full-document scan.

## Repository structure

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

### Key classes

| File | Responsibility |
|---|---|
| `ChatbotLlamaApplication.java` | Spring Boot application entry point. |
| `AIConfig.java` | Defines system prompts, a chat-memory bean, and a Spring AI `ChatClient` configured with memory and retrieval advisors. |
| `DocumentController.java` | Accepts PDF uploads, extracts pages, splits text, and adds chunks to the vector store. |
| `ChatController.java` | Implements the current `/api/ask` endpoint using explicit similarity search and prompt construction. |
| `UploadResult.java` | Record used as the response type for PDF upload. |
| `application.yml` | Configures Ollama models, pgvector, and multipart upload limits. |
| `compose.yaml` | Defines the PostgreSQL/pgvector development service. |

## How document ingestion works

The upload endpoint is implemented in `DocumentController`.

1. The endpoint receives a multipart request with a `file` field.
2. `PagePdfDocumentReader` reads the uploaded PDF and produces page-level Spring AI `Document` objects.
3. `TokenTextSplitter` splits those documents into smaller chunks. The configured chunk size is 300.
4. `vectorStore.add(chunks)` stores the chunks. The pgvector integration uses the configured Ollama embedding model to create embeddings as part of vector-store ingestion.
5. The endpoint returns an `UploadResult` containing the original filename, page count, and chunk count (the record's current component names are not descriptive).

Relevant implementation:

- `DocumentController.upload(...)`
- `PagePdfDocumentReader`
- `TokenTextSplitter.builder().withChunkSize(300)`
- `VectorStore.add(...)`

**Important:** the current controller does not explicitly validate that the uploaded file is a PDF, check for an empty file, enforce a per-user document boundary, or handle duplicate uploads. The configured multipart limit is 20 MB per file and 20 MB per request.

## How question answering works

The `GET /api/ask` endpoint in `ChatController`:

1. Reads the `question` request parameter.
2. Calls `vectorStore.similaritySearch` with the question, `topK(5)`, and similarity threshold `0.7`.
3. Converts the returned documents into source blocks. The prompt includes the document text and attempts to include `file_name` and `page_number` metadata.
4. Sends the assembled prompt and question to the chat model using a `ChatClient` configured with `SYSTEM_BOOK_PROMPT`.
5. Returns the generated content as a string.

The retrieval parameters used by this controller are:

| Parameter | Value |
|---|---:|
| Maximum retrieved chunks | 5 |
| Similarity threshold | 0.7 |
| Search input | User question |

A low number of retrieved chunks can work for focused questions, but it is not sufficient evidence that an entire chapter or book has been considered.

## Conversation memory and RAG configuration

`AIConfig` declares the following beans:

### Chat memory

`MessageWindowChatMemory` is configured with a maximum window of 10 messages and exposed as a `ChatMemory` bean.

### Chat client advisors

The configured `ChatClient` includes:

- `MessageChatMemoryAdvisor`, backed by the chat-memory bean.
- `QuestionAnswerAdvisor`, backed by the injected `VectorStore`, configured with `topK(5)` and similarity threshold `0.70`.

The configured client uses `SYSTEM_PROMPT_2` as its default system prompt.

**Wiring distinction:** the `ChatClient` bean configured in `AIConfig` is not the client used by the current `ChatController`. The controller injects a `ChatClient.Builder`, applies `SYSTEM_BOOK_PROMPT`, and builds a separate client. Consequently, the controller's current request path does not automatically use the memory and `QuestionAnswerAdvisor` configured on the `AIConfig.chatClient` bean. The controller also does not pass a conversation identifier to a memory advisor. Do not assume multi-turn memory is active for `/api/ask` without changing this wiring.

### System prompts

Three prompt constants are present in `AIConfig`:

- `SYSTEM_PROMPT_2`: a document-aware assistant prompt.
- `SYSTEM_PROMPT`: a stricter source-grounded prompt that asks for page and paragraph references.
- `SYSTEM_BOOK_PROMPT`: a more detailed book-reading assistant prompt covering book summaries, chapter summaries, question answering, takeaways, retrieval limitations, and response formatting.

The current `ChatController` uses `SYSTEM_BOOK_PROMPT`. The configured `ChatClient` bean in `AIConfig` uses `SYSTEM_PROMPT_2`.

## Prerequisites

Install or make available:

- JDK 17.
- Docker with Docker Compose support.
- Ollama.
- The Ollama chat model `llama3.2:3b`.
- The Ollama embedding model `nomic-embed-text`.

Pull the models:

```bash
ollama pull llama3.2:3b
ollama pull nomic-embed-text
```

Ensure the Ollama service is running and reachable at the endpoint expected by Spring AI's Ollama auto-configuration (normally `http://localhost:11434` when running locally).

## Running the application

### 1. Start PostgreSQL with pgvector

From the repository root:

```bash
docker compose up -d
```

The Compose file defines a PostgreSQL 16/pgvector service with:

| Setting | Value |
|---|---|
| Database | `mydatabase` |
| User | `myuser` |
| Password | `secret` |
| Published port | `5432` |

These are development credentials. Do not use them in a production deployment.

The repository includes Spring Boot Docker Compose development dependencies, which can participate in service-connection configuration when the application is run through the supported Spring Boot development workflow.

### 2. Start Ollama and ensure the models are available

```bash
ollama serve
```

In another terminal, verify the models:

```bash
ollama list
```

### 3. Run the Spring Boot application

On macOS/Linux:

```bash
./gradlew bootRun
```

On Windows:

```powershell
.\gradlew.bat bootRun
```

The application uses Spring Boot's configured web server. Unless overridden, the usual local address is `http://localhost:8080`.

### 4. Upload a PDF

```bash
curl -X POST "http://localhost:8080/api/document" \
  -F "file=@/path/to/document.pdf"
```

### 5. Ask a question

```bash
curl --get "http://localhost:8080/api/ask" \
  --data-urlencode "question=What is the central theme of this document?"
```

## API reference

### Upload a document

**Endpoint:** `POST /api/document`

**Content type:** `multipart/form-data`

**Form field:**

| Name | Type | Required | Description |
|---|---|---|---|
| `file` | File | Yes | PDF document to ingest. |

**Example:**

```bash
curl -X POST "http://localhost:8080/api/document" \
  -F "file=@book.pdf"
```

The response is serialized from the `UploadResult` record. Its current fields are:

- `originalFilename`
- `p1`: currently receives the page count as an `Object`
- `size`: receives the chunk count

The field name `p1` should be renamed to something meaningful (for example, `pageCount`) and typed as an integer.

### Ask a question

**Endpoint:** `GET /api/ask`

**Query parameter:**

| Name | Type | Required | Description |
|---|---|---|---|
| `question` | String | Yes | Natural-language question to ask about the ingested document content. |

**Example:**

```bash
curl --get "http://localhost:8080/api/ask" \
  --data-urlencode "question=Summarize the main argument."
```

The endpoint returns the LLM response as plain text. The current endpoint does not accept a document ID, book ID, user ID, or conversation ID.

## Configuration

The main configuration lives in `src/main/resources/application.yml`.

### Ollama chat model

```yaml
spring:
  ai:
    ollama:
      chat:
        options:
          model: llama3.2:3b
          temperature: 0.3
          think-option: false
```

### Embedding model

```yaml
spring:
  ai:
    ollama:
      embedding:
        options:
          model: nomic-embed-text
```

### pgvector

```yaml
spring:
  ai:
    vectorstore:
      pgvector:
        initialize-schema: true
        dimensions: 768
        distance: COSINE_DISTANCE
        table-name: vector_store
        schema-name: public
        content-field-name: content
        metadata-field-name: metadata
        embedding-field-name: embedding
```

The configured embedding dimension is 768. It must match the dimensions produced by the selected embedding model. Schema initialization is enabled.

### Upload size limits

```yaml
spring:
  servlet:
    multipart:
      max-file-size: 20MB
      max-request-size: 20MB
```

When changing models or database settings, keep model dimensions, pgvector schema, and application properties consistent.

## Current limitations and recommended improvements

The following are observations from the current source code, not claims that these capabilities already exist.

### 1. Use one clearly defined ChatClient path

The application currently has two chat-client construction paths. The `AIConfig` bean includes memory and `QuestionAnswerAdvisor`, while the controller builds another client and manually performs similarity search.

Choose one approach:

- Inject the configured `ChatClient` bean and use its advisors consistently; or
- Keep explicit retrieval in a dedicated retrieval service and configure the controller's client intentionally.

Avoid accidentally doing both advisor-based retrieval and manual retrieval in the same request, as that can duplicate retrieval and context.

### 2. Add conversation identifiers and memory isolation

The current `/api/ask` API has no conversation identifier. A production chat API should accept a stable conversation ID and pass it to the memory advisor so that messages from different conversations do not mix. Memory persistence and lifecycle should also be explicitly designed.

### 3. Support whole-book and whole-chapter summaries

The current retrieval path is limited to five semantically similar chunks. This is useful for targeted questions but cannot guarantee comprehensive coverage of a book or chapter.

For long-form summaries, consider a dedicated retrieval strategy:

1. Identify the target document (and chapter, if applicable).
2. Fetch all chunks belonging to that document or chapter using metadata filters, not similarity top-k alone.
3. Preserve page/chunk ordering.
4. Summarize in batches if the total context exceeds the model's context window.
5. Combine intermediate summaries into a final structured summary.
6. Retain page-level source references throughout the process.

This can be implemented as a separate `BookSummaryService` or `DocumentSummaryService`, rather than weakening the normal question-answering retrieval settings.

### 4. Make document metadata and source citations reliable

The chat controller expects metadata keys `file_name` and `page_number`, but the ingestion controller does not explicitly set or normalize those keys in the code shown. Verify the metadata emitted by `PagePdfDocumentReader` and ensure the required fields are consistently attached to every chunk.

For durable citations, store a document ID, original filename, page number, and chunk index as explicit metadata. Return sources separately from generated answer text where possible.

### 5. Isolate documents and users

The current API queries a shared vector store without a document or user filter. As a result, questions can retrieve chunks across all ingested documents. Add document ownership and retrieval filters before using the service with multiple users or unrelated books.

### 6. Improve upload validation and error handling

Recommended checks include:

- Reject empty uploads and unsupported file types.
- Validate PDF content rather than relying only on the filename or content type.
- Handle parsing and embedding failures with useful HTTP responses.
- Set upload limits appropriate to the deployment.
- Avoid returning internal exception details to clients.
- Add duplicate-document handling and a document deletion/re-indexing workflow.

### 7. Improve API design

Consider using `POST /api/chat` with a request body containing `question`, `documentId`, and `conversationId`. This is easier to evolve than a GET endpoint for chat requests and supports explicit retrieval scope.

Use response DTOs instead of a bare string, for example an answer plus source references and conversation metadata.

### 8. Protect configuration and deployment

The Compose file currently contains a hard-coded database password. Move credentials and environment-specific settings into environment variables or a secret manager. Add authentication, authorization, rate limits, health checks, and production database configuration before exposing the API publicly.

### 9. Add tests and observability

The repository has test dependencies but no test source files in the current tree. Add unit tests for ingestion and retrieval orchestration, controller tests for validation and HTTP responses, and integration tests for pgvector/Ollama boundaries. Record retrieval latency, number of chunks retrieved, model latency, and failures without logging sensitive document contents.

## Development

Build the project:

```bash
./gradlew build
```

Run tests:

```bash
./gradlew test
```

The project uses the Gradle wrapper, so a separately installed Gradle distribution is not required.

## License

No license file was present in the repository tree inspected for this documentation. Add a `LICENSE` file if the project is intended for public reuse, and select a license that reflects the intended permissions and obligations.
