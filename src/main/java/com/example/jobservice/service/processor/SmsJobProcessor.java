package com.example.jobservice.service.processor;

import com.example.jobservice.domain.Job;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

@Component
@Slf4j
public class SmsJobProcessor extends AbstractSimulatedJobProcessor {

    @Override
    public String jobType() {
        return "SMS";
    }

    @Override
    protected void doProcess(Job job) {
        log.debug("Sending SMS for job {}", job.getId());
    }
}
