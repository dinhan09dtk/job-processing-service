package com.example.jobservice.service.processor;

import com.example.jobservice.domain.Job;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

@Component
@Slf4j
public class ReportJobProcessor extends AbstractSimulatedJobProcessor {

    @Override
    public String jobType() {
        return "REPORT";
    }

    @Override
    protected void doProcess(Job job) {
        log.debug("Generating report for job {}", job.getId());
    }
}
