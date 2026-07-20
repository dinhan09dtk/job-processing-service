package com.example.jobservice.service.processor;

import com.example.jobservice.domain.Job;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JobProcessorRegistryTest {

    @Test
    void exposesEveryRegisteredType() {
        JobProcessorRegistry registry = new JobProcessorRegistry(
                List.of(new EmailJobProcessor(), new SmsJobProcessor(), new ReportJobProcessor()));

        assertThat(registry.supportedTypes()).containsExactly("EMAIL", "REPORT", "SMS");
        assertThat(registry.supports("EMAIL")).isTrue();
        assertThat(registry.supports("EMIAL")).isFalse();
    }

    @Test
    void refusesToStartWhenTwoProcessorsClaimTheSameType() {
        assertThatThrownBy(() -> new JobProcessorRegistry(
                List.of(new EmailJobProcessor(), processorFor("EMAIL"))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("EMAIL")
                .hasMessageContaining(EmailJobProcessor.class.getName());
    }

    @Test
    void refusesToStartOnBlankJobType() {
        assertThatThrownBy(() -> new JobProcessorRegistry(List.of(processorFor("  "))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("blank jobType()");
    }

    private static JobProcessor processorFor(String jobType) {
        return new JobProcessor() {
            @Override
            public String jobType() {
                return jobType;
            }

            @Override
            public void process(Job job) {
            }
        };
    }
}
