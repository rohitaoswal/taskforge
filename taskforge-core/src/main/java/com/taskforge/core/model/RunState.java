package com.taskforge.core.model;

public enum RunState {
    PENDING,
    RUNNING,
    SUCCEEDED,
    RETRY_WAIT,
    DEAD;

    public boolean isTerminal() {
        return this == SUCCEEDED || this == DEAD;
    }
}
