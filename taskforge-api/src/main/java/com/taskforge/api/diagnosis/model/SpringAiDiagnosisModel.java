package com.taskforge.api.diagnosis.model;

import java.util.List;
import java.util.Objects;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;

public final class SpringAiDiagnosisModel implements DiagnosisModel {

    private final org.springframework.ai.chat.model.ChatModel chatModel;
    private final String modelName;

    public SpringAiDiagnosisModel(
            org.springframework.ai.chat.model.ChatModel chatModel, String modelName) {
        this.chatModel = Objects.requireNonNull(chatModel, "chatModel must not be null");
        this.modelName = Objects.requireNonNull(modelName, "modelName must not be null");
    }

    @Override
    public String generate(String systemPrompt, String userPrompt) {
        Prompt prompt =
                new Prompt(
                        List.of(
                                new SystemMessage(systemPrompt),
                                new UserMessage(userPrompt)));
        ChatResponse response = chatModel.call(prompt);
        if (response == null
                || response.getResult() == null
                || response.getResult().getOutput() == null
                || response.getResult().getOutput().hasToolCalls()) {
            throw new IllegalStateException("model returned no usable text");
        }
        return response.getResult().getOutput().getText();
    }

    public String modelName() {
        return modelName;
    }
}
