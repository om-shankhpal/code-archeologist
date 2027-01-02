
package com.codearcheologist.controller;

import com.codearcheologist.dto.RepositoryStatusResponse;
import com.codearcheologist.service.RepositoryManagementService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/repositories")
public class RepositoryStatusController {

    private final RepositoryManagementService managementService;

    public RepositoryStatusController(RepositoryManagementService managementService) {
        this.managementService = managementService;
    }

    @GetMapping("/status")
    public RepositoryStatusResponse checkStatus(@RequestParam String repositoryUrl) {
        return managementService.getRepositoryStatus(repositoryUrl);
    }
}
