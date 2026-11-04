package com.example.scheduler.job.entity;

public enum JobStatus {
    SCHEDULED,
    RUNNING,
    RETRYING,
    SUCCEEDED,
    DEAD,
    CANCELLED
}
