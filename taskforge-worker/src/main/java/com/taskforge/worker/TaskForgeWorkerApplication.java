package com.taskforge.worker;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class TaskForgeWorkerApplication {

    private static final Logger log = LoggerFactory.getLogger(TaskForgeWorkerApplication.class);

    public static void main(String[] args) {
        SpringApplication.run(TaskForgeWorkerApplication.class, args);
        log.info("TaskForge worker is running; job polling and execution are not implemented in M1.");
    }
}
