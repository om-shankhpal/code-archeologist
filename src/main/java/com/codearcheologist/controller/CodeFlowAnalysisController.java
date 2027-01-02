
package com.codearcheologist.controller;

import com.codearcheologist.service.CodeFlowAnalysisService;
import com.codearcheologist.support.RepositoryUrlNormalizer;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

@RestController
@RequestMapping("/api/repositories")
public class CodeFlowAnalysisController {

    private final CodeFlowAnalysisService flowAnalysisService;

    public CodeFlowAnalysisController(
            CodeFlowAnalysisService flowAnalysisService) {
        this.flowAnalysisService = flowAnalysisService;
    }

    @PostMapping("/flow")
    public Map<String, String> analyzeCodeFlow(
            @Valid @RequestBody CodeFlowRequest request) {
        String canonicalUrl = RepositoryUrlNormalizer
                .normalize(request.repositoryUrl())
                .canonicalUrl();

        String result = flowAnalysisService.analyzeCodeFlow(
                canonicalUrl,
                request.flowDescription());

        return Map.of("flowAnalysis", result);
    }

    public record CodeFlowRequest(

            @NotBlank(message = "Repository URL is required.") String repositoryUrl,

            @NotBlank(message = "Flow description is required.") @Size(max = 500, message = "Flow description must not exceed 500 characters.") String flowDescription

    ) {
    }
}
