package com.example.jobservice.service.processor;

import com.example.jobservice.service.exception.PermanentJobProcessingException;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Routes a job to the processor registered for its type. Spring injects every
 * {@link JobProcessor} bean, so a new job type needs no change here.
 */
@Component
public class JobProcessorRegistry {

    private final Map<String, JobProcessor> processorsByType;

    JobProcessorRegistry(List<JobProcessor> processors) {
        Map<String, JobProcessor> byType = new LinkedHashMap<>();
        for (JobProcessor processor : processors) {
            String jobType = processor.jobType();
            if (StringUtils.isBlank(jobType)) {
                throw new IllegalStateException(
                        processor.getClass().getName() + " returns a blank jobType()");
            }
            JobProcessor duplicate = byType.putIfAbsent(jobType, processor);
            if (duplicate != null) {
                throw new IllegalStateException("Two processors claim job type '" + jobType + "': "
                        + duplicate.getClass().getName() + " and " + processor.getClass().getName());
            }
        }
        this.processorsByType = Map.copyOf(byType);
    }

    public boolean supports(String jobType) {
        return processorsByType.containsKey(jobType);
    }

    public Set<String> supportedTypes() {
        return new TreeSet<>(processorsByType.keySet());
    }

    public JobProcessor processorFor(String jobType) {
        JobProcessor processor = processorsByType.get(jobType);
        if (processor == null) {
            throw new PermanentJobProcessingException(
                    "No processor registered for job type '" + jobType + "'");
        }
        return processor;
    }
}
