package com.codearcheologist.support;

import com.codearcheologist.exception.ApiException;
import com.codearcheologist.exception.ErrorCode;
import com.codearcheologist.support.RepositoryUrlNormalizer.NormalizedRepositoryUrl;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RepositoryUrlNormalizerTest {

    @ParameterizedTest
    @CsvSource({
            "http://www.github.com/Owner/Repo.git/, Owner, Repo, owner/repo, https://github.com/Owner/Repo",
            "https://github.com/Owner/Repo, Owner, Repo, owner/repo, https://github.com/Owner/Repo",
            "https://github.com/owner/repo/, owner, repo, owner/repo, https://github.com/owner/repo",
            "https://www.github.com/owner/repo, owner, repo, owner/repo, https://github.com/owner/repo",
            "http://github.com/owner/repo, owner, repo, owner/repo, https://github.com/owner/repo",
            "HTTP://WWW.GITHUB.COM/Owner/Repo.GIT/, Owner, Repo, owner/repo, https://github.com/Owner/Repo",
            "https://github.com/Owner/Repo.Git, Owner, Repo, owner/repo, https://github.com/Owner/Repo",
            "https://github.com/owner/repo///, owner, repo, owner/repo, https://github.com/owner/repo",
            "'  https://github.com/Owner/Repo.git  ', Owner, Repo, owner/repo, https://github.com/Owner/Repo",
            "https://github.com/my_org-1.2/my.repo_v2-beta, my_org-1.2, my.repo_v2-beta, my_org-1.2/my.repo_v2-beta, https://github.com/my_org-1.2/my.repo_v2-beta",
            "https://github.com/org/my.repo.git, org, my.repo, org/my.repo, https://github.com/org/my.repo"
    })
    void normalizesValidGitHubUrls(
            String input,
            String expectedOwner,
            String expectedName,
            String expectedSlug,
            String expectedCanonicalUrl
    ) {
        NormalizedRepositoryUrl result = RepositoryUrlNormalizer.normalize(input);

        assertThat(result.owner()).isEqualTo(expectedOwner);
        assertThat(result.name()).isEqualTo(expectedName);
        assertThat(result.slug()).isEqualTo(expectedSlug);
        assertThat(result.canonicalUrl()).isEqualTo(expectedCanonicalUrl);
    }

    @Test
    void acceptanceCriteriaVariantsProduceIdenticalSlug() {
        NormalizedRepositoryUrl first = RepositoryUrlNormalizer.normalize("http://www.github.com/Owner/Repo.git/");
        NormalizedRepositoryUrl second = RepositoryUrlNormalizer.normalize("https://github.com/Owner/Repo");
        NormalizedRepositoryUrl third = RepositoryUrlNormalizer.normalize("https://github.com/owner/repo/");

        assertThat(first.slug()).isEqualTo("owner/repo");
        assertThat(second.slug()).isEqualTo("owner/repo");
        assertThat(third.slug()).isEqualTo("owner/repo");
        assertThat(first.canonicalUrl()).isEqualTo(second.canonicalUrl());
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {
            "   ",
            "\t\n",
            "github.com/owner",
            "github.com/owner/repo",
            "git@github.com:owner/repo.git",
            "ssh://git@github.com/owner/repo.git",
            "git://github.com/owner/repo.git",
            "ftp://github.com/owner/repo",
            "javascript:alert(1)",
            "file:///etc/passwd",
            "https://gitlab.com/owner/repo",
            "https://bitbucket.org/owner/repo",
            "https://api.github.com/owner/repo",
            "https://gist.github.com/owner/repo",
            "https://codeload.github.com/owner/repo",
            "https://raw.githubusercontent.com/owner/repo",
            "https://github.com.evil.com/owner/repo",
            "https://evilgithub.com/owner/repo",
            "https://github.com./owner/repo",
            "https://127.0.0.1/owner/repo",
            "https://github.com@evil.com/owner/repo",
            "https://user:pass@github.com/owner/repo",
            "https://github.com:443/owner/repo",
            "https://github.com:8443/owner/repo",
            "https://github.com:/owner/repo",
            "https://@github.com/owner/repo",
            "https://github.com",
            "https://github.com/",
            "https://github.com/owner",
            "https://github.com/owner/",
            "https://github.com/owner/repo/tree/main",
            "https://github.com/owner/repo/blob/main/README.md",
            "https://github.com/owner/repo/issues",
            "https://github.com/owner/repo/.git",
            "https://github.com//owner/repo",
            "https://github.com/owner//repo",
            "https://github.com/owner/repo?tab=readme-ov-file",
            "https://github.com/owner/repo?",
            "https://github.com/owner/repo#readme",
            "https://github.com/owner/repo#",
            "https://github.com/owner/repo.git?ref=main",
            "https://github.com/owner/.git",
            "https://github.com/owner/..git",
            "https://github.com/owner/...git",
            "https://github.com/owner/repo.git.git",
            "https://github.com/owner/..",
            "https://github.com/../repo",
            "https://github.com/./repo",
            "https://github.com/owner/.",
            "https://github.com/owner/repo%2Ftree%2Fmain",
            "https://github.com/owner/%2e%2e",
            "https://github.com/owner/repo' OR '1'='1",
            "https://github.com/owner/repo'OR'1'='1",
            "https://github.com/owner/repo\"foo",
            "https://github.com/owner/repo\\evil",
            "https://github.com/owner/re po",
            "https://github.com/owner/repo\n",
            "https://github.com/owner/repo\r\n",
            "https://github.com/ownér/repo",
            "https://g\u0456thub.com/owner/repo",
            "\u00A0https://github.com/owner/repo",
            "https://github.com/owner/repo\u00A0",
            "\u2003https://github.com/owner/repo",
            "https://github.com/owner/repo\u2003",
            "\uFEFFhttps://github.com/owner/repo"
    })
    void rejectsInvalidOrUnsafeRepositoryUrls(String input) {
        assertThatThrownBy(() -> RepositoryUrlNormalizer.normalize(input))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> {
                    ApiException apiEx = (ApiException) ex;
                    assertThat(apiEx.getErrorCode()).isEqualTo(ErrorCode.INVALID_REPOSITORY_URL);
                    assertThat(apiEx.getStatus()).isEqualTo(HttpStatus.BAD_REQUEST);
                    assertThat(apiEx.getFieldErrors()).containsKey("repositoryUrl");
                });
    }

    @Test
    void rejectsRepositoryUrlWithSegmentExceedingMaxLength() {
        String longSegment = "a".repeat(121);
        assertThatThrownBy(() -> RepositoryUrlNormalizer.normalize("https://github.com/" + longSegment + "/repo"))
                .isInstanceOf(ApiException.class)
                .extracting(ex -> ((ApiException) ex).getErrorCode())
                .isEqualTo(ErrorCode.INVALID_REPOSITORY_URL);

        assertThatThrownBy(() -> RepositoryUrlNormalizer.normalize("https://github.com/owner/" + longSegment))
                .isInstanceOf(ApiException.class)
                .extracting(ex -> ((ApiException) ex).getErrorCode())
                .isEqualTo(ErrorCode.INVALID_REPOSITORY_URL);

        String excessiveSlashes = "https://github.com/owner/repo" + "/".repeat(500);
        assertThatThrownBy(() -> RepositoryUrlNormalizer.normalize(excessiveSlashes))
                .isInstanceOf(ApiException.class)
                .extracting(ex -> ((ApiException) ex).getErrorCode())
                .isEqualTo(ErrorCode.INVALID_REPOSITORY_URL);
    }

    @ParameterizedTest
    @CsvSource({
            "owner/repo, owner/repo",
            "Owner/Repo, owner/repo",
            "my_org-1.2/my.repo_v2-beta, my_org-1.2/my.repo_v2-beta"
    })
    void validatesAndLowercasesValidSlugs(String input, String expected) {
        assertThat(RepositoryUrlNormalizer.validateSlug(input)).isEqualTo(expected);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {
            "   ",
            " owner/repo",
            "owner/repo ",
            "owner/repo\n",
            "owner",
            "/owner/repo",
            "owner/repo/",
            "owner/repo/extra",
            "owner/repo.git",
            "owner/..",
            "../repo",
            "./repo",
            "owner/.",
            "owner/repo' OR '1'='1",
            "owner/repo'OR'1'='1",
            "owner/repo\"bad",
            "owner/repo\\bad",
            "owner/%2e%2e",
            "ownér/repo",
            "owner/repo\u00A0",
            "owner/repo\u2003",
            "\uFEFFowner/repo",
            "owner/..git",
            "owner/...git"
    })
    void rejectsInvalidOrUnsafeSlugs(String slug) {
        assertThatThrownBy(() -> RepositoryUrlNormalizer.validateSlug(slug))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> {
                    ApiException apiEx = (ApiException) ex;
                    assertThat(apiEx.getErrorCode()).isEqualTo(ErrorCode.INVALID_REPOSITORY_URL);
                    assertThat(apiEx.getStatus()).isEqualTo(HttpStatus.BAD_REQUEST);
                    assertThat(apiEx.getFieldErrors()).containsKey("repositorySlug");
                });
    }

    @Test
    void rejectsSlugWithSegmentExceedingMaxLength() {
        String longSegment = "b".repeat(121);
        assertThatThrownBy(() -> RepositoryUrlNormalizer.validateSlug("owner/" + longSegment))
                .isInstanceOf(ApiException.class)
                .extracting(ex -> ((ApiException) ex).getErrorCode())
                .isEqualTo(ErrorCode.INVALID_REPOSITORY_URL);
    }
}
