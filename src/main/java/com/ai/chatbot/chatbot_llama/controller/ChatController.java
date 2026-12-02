package com.ai.chatbot.chatbot_llama.controller;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.stream.Collectors;

import static com.ai.chatbot.chatbot_llama.AIConfig.SYSTEM_BOOK_PROMPT;
import static com.ai.chatbot.chatbot_llama.AIConfig.SYSTEM_PROMPT;


/**
 * v1 of document chatbot using llama
 */
@RestController
public class ChatController {
   private final VectorStore vectorStore;

    private final ChatClient chatClientlocal;


    public ChatController(ChatClient.Builder chatClient, VectorStore vectorStore) {
        this.chatClientlocal = chatClient.defaultSystem(SYSTEM_BOOK_PROMPT).build();
        this.vectorStore = vectorStore;
    }

    @GetMapping("/api/ask")
    public String ask(@RequestParam String question) {
        // 1. Retrieve: find the 5 chunks in meaning to the question
        List<Document> matches = vectorStore.similaritySearch(SearchRequest.builder().query(question)
                .similarityThreshold(0.7)
                .topK(5)
                .build());

        // 2. Augment: put those chunks in the prompt, with their file and page
        String sources = matches.stream()
                .map( d-> "<source file=\"%s\" page=" +
                        "\"%s\">%n%s%n</source>".formatted(d.getMetadata().get("file_name"), d.getMetadata().get("page_number"), d.getText()))
                .collect(Collectors.joining("\n\n"));

     return chatClientlocal.prompt().user("Sources:\n" + sources + "\n\nQuestion: " + question)
               .call()
              .content();
    }
}

