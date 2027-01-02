
package com.codearcheologist.controller;

import com.codearcheologist.service.RepositoryRetrievalService;
import com.codearcheologist.support.RepositoryUrlNormalizer;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/repositories")
public class RepositoryStatusController {

    private final RepositoryRetrievalService retrievalService;

    public RepositoryStatusController(
            RepositoryRetrievalService retrievalService) {
        this.retrievalService = retrievalService;
    }

    @GetMapping("/status")
    public RepositoryStatus checkStatus(
            @RequestParam String repositoryUrl) {
        String canonicalUrl = RepositoryUrlNormalizer
                .normalize(repositoryUrl)
                .canonicalUrl();

        boolean indexed = retrievalService.isRepositoryIndexed(canonicalUrl);

        return new RepositoryStatus(canonicalUrl, indexed);
    }

    public record RepositoryStatus(
            String repositoryUrl,
            boolean indexed) {
    }
}
