package com.taskforge.core.execution;

public interface JobLogger {

    void info(String message);

    void warn(String message);

    void error(String message);
}
