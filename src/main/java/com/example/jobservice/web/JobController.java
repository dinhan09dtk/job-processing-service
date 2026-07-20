package com.example.jobservice.web;

import com.example.jobservice.domain.Job;
import com.example.jobservice.domain.JobStatus;
import com.example.jobservice.service.JobProcessingService;
import com.example.jobservice.service.JobService;
import com.example.jobservice.service.ProcessingResult;
import com.example.jobservice.web.dto.CreateJobRequest;
import com.example.jobservice.web.dto.JobResponse;
import com.example.jobservice.web.dto.PageResponse;
import com.example.jobservice.web.dto.ProcessResultResponse;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;
import java.util.UUID;

@RestController
@RequestMapping("/api/jobs")
@RequiredArgsConstructor
public class JobController {

    // Clamped rather than rejected, mirroring Spring Data REST's max-page-size behaviour:
    // an oversized request still succeeds, it just cannot force an unbounded scan.
    private static final int MAX_PAGE_SIZE = 100;

    private final JobService jobService;
    private final JobProcessingService jobProcessingService;

    @PostMapping
    public ResponseEntity<JobResponse> createJob(@Valid @RequestBody CreateJobRequest request) {
        Job job = jobService.createJob(request.type(), request.payload());
        JobResponse body = JobResponse.from(job);
        return ResponseEntity.created(URI.create("/api/jobs/" + job.getId())).body(body);
    }

    @GetMapping("/{id}")
    public JobResponse getJob(@PathVariable UUID id) {
        return JobResponse.from(jobService.getJob(id));
    }

    @GetMapping
    public PageResponse<JobResponse> listJobs(
            @RequestParam(required = false) JobStatus status,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        Pageable pageable = PageRequest.of(page, Math.min(size, MAX_PAGE_SIZE),
                Sort.by(Sort.Direction.DESC, "createdAt"));
        Page<Job> jobs = jobService.listJobs(status, pageable);
        return PageResponse.from(jobs, JobResponse::from);
    }

    @PostMapping("/process")
    public ProcessResultResponse process() {
        ProcessingResult result = jobProcessingService.processPendingJobs();
        return new ProcessResultResponse(
                result.claimed(), result.succeeded(), result.failedRetryable(),
                result.failedTerminal(), result.durationMs());
    }
}
