package com.onebuild.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.Executor;

@Configuration
@EnableAsync
public class AsyncConfig {

    @Bean(name = "taskExecutor")
    public Executor taskExecutor(AppProperties props) {
        AppProperties.Task task = props.getTask() == null ? new AppProperties.Task() : props.getTask();
        int core = Math.max(1, task.getCorePoolSize());
        int max = Math.max(core, task.getMaxPoolSize());
        int queue = Math.max(0, task.getQueueCapacity());
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(core);
        executor.setMaxPoolSize(max);
        executor.setQueueCapacity(queue);
        executor.setThreadNamePrefix("ob-task-");
        executor.initialize();
        return executor;
    }
}
