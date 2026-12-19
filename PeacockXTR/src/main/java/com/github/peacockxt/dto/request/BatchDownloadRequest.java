package com.github.peacockxt.dto.request;

import jakarta.validation.constraints.NotEmpty;

import java.util.List;

public class BatchDownloadRequest {
    @NotEmpty(message = "The objectNames list must not be empty")
    private List<String> objectNames;

    public BatchDownloadRequest() {}

    public BatchDownloadRequest(List<String> objectNames) {
        this.objectNames = objectNames;
    }

    public List<String> getObjectNames() {
        return objectNames;
    }

    public void setObjectNames(List<String> objectNames) {
        this.objectNames = objectNames;
    }
}