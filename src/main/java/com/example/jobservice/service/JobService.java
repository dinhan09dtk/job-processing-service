package com.example.jobservice.service;

import com.example.jobservice.domain.Job;
import com.example.jobservice.domain.JobStatus;
import com.example.jobservice.repository.JobRepository;
import com.example.jobservice.service.exception.JobNotFoundException;
import com.example.jobservice.service.exception.UnsupportedJobTypeException;
import com.example.jobservice.service.processor.JobProcessorRegistry;
import com.fasterxml.jackson.databind.JsonNode;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

@Service
@RequiredArgsConstructor
@Transactional
public class JobService {

    private final JobRepository jobRepository;
    private final JobProcessorRegistry jobProcessorRegistry;

    public Job createJob(String type, JsonNode payload) {
        if (!jobProcessorRegistry.supports(type)) {
            throw new UnsupportedJobTypeException(type, jobProcessorRegistry.supportedTypes());
        }
        Job job = Job.createPending(type, payload);
        return jobRepository.save(job);
    }

    @Transactional(readOnly = true)
    public Job getJob(UUID id) {
        return jobRepository.findById(id).orElseThrow(() -> new JobNotFoundException(id));
    }

    @Transactional(readOnly = true)
    public Page<Job> listJobs(JobStatus status, Pageable pageable) {
        if (status == null) {
            return jobRepository.findAll(pageable);
        }
        return jobRepository.findByStatus(status, pageable);
    }
}
