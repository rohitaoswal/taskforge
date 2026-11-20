package com.taskforge.core;

import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

class NoAiDependencyTest {

    @Test
    void coreClasspathHasNoSpringAiOrOllamaClient() {
        assertThrows(
                ClassNotFoundException.class,
                () -> Class.forName("org.springframework.ai.chat.model.ChatModel"));
        assertThrows(
                ClassNotFoundException.class,
                () -> Class.forName("org.springframework.ai.ollama.OllamaChatModel"));
    }
}
