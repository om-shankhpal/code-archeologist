package com.codearcheologist.support;

import com.codearcheologist.exception.ApiException;
import com.codearcheologist.exception.ErrorCode;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Single canonical parser, validator, and normalizer for public GitHub repository URLs
 * and {@code owner/repo} slugs.
 */
public final class RepositoryUrlNormalizer {

    private static final String INVALID_URL_MESSAGE =
            "Only valid public GitHub repository URLs (github.com/owner/repo) are supported.";
    private static final String INVALID_SLUG_MESSAGE =
            "Repository slug must match owner/repo using only ASCII letters, digits, '_', '.', or '-'.";

    private static final String FIELD_REPOSITORY_URL = "repositoryUrl";
    private static final String FIELD_REPOSITORY_SLUG = "repositorySlug";

    private static final String GITHUB_HOST = "github.com";
    private static final String WWW_GITHUB_HOST = "www.github.com";
    private static final String GIT_SUFFIX = ".git";
    private static final int MAX_SEGMENT_LENGTH = 120;
    private static final int MAX_SLUG_LENGTH = MAX_SEGMENT_LENGTH * 2 + 1;
    private static final int MAX_URL_LENGTH = 500;

    private static final Pattern SEGMENT_PATTERN = Pattern.compile("^[A-Za-z0-9_.-]+$");

    private RepositoryUrlNormalizer() {
    }

    /**
     * Parses, validates, and normalizes a public GitHub repository URL.
     *
     * <p>Accepts {@code http://} or {@code https://} URLs on {@code github.com} or {@code www.github.com}
     * with exactly two path segments ({@code owner}/{@code repo}), optional trailing slashes, and an
     * optional single {@code .git} suffix. Rejects non-GitHub hosts, credentials, explicit ports,
     * query strings, fragments, subpaths, percent-encoding, control characters, path traversal segments,
     * and characters outside {@code ^[A-Za-z0-9_.-]+$}.</p>
     *
     * @param rawUrl the user- or client-supplied repository URL
     * @return the normalized repository identity with display casing preserved and lowercased slug
     * @throws ApiException with {@link ErrorCode#INVALID_REPOSITORY_URL} when invalid
     */
    public static NormalizedRepositoryUrl normalize(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            throw invalidUrl("is required");
        }

        if (rawUrl.length() > MAX_URL_LENGTH) {
            throw invalidUrl("must not exceed " + MAX_URL_LENGTH + " characters");
        }

        if (containsControlChar(rawUrl)) {
            throw invalidUrl("must not contain control characters");
        }

        String trimmed = rawUrl.trim();

        if (containsControlOrWhitespace(trimmed) || trimmed.indexOf('\\') >= 0) {
            throw invalidUrl("must not contain whitespace, control characters, or backslashes");
        }

        if (trimmed.indexOf('?') >= 0 || trimmed.indexOf('#') >= 0) {
            throw invalidUrl("must not include query parameters or fragments");
        }

        URI uri;
        try {
            uri = new URI(trimmed);
        } catch (URISyntaxException ex) {
            throw invalidUrl("must match github.com/owner/repo");
        }

        String scheme = uri.getScheme();
        if (scheme == null
                || (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))) {
            throw invalidUrl("must use http or https scheme");
        }

        if (uri.getRawUserInfo() != null) {
            throw invalidUrl("must not include user credentials");
        }

        if (uri.getPort() != -1) {
            throw invalidUrl("must not specify a port");
        }

        String rawAuthority = uri.getRawAuthority();
        if (rawAuthority == null
                || (!GITHUB_HOST.equalsIgnoreCase(rawAuthority) && !WWW_GITHUB_HOST.equalsIgnoreCase(rawAuthority))) {
            throw invalidUrl("host must be github.com");
        }

        String host = uri.getHost();
        if (host == null
                || (!GITHUB_HOST.equalsIgnoreCase(host) && !WWW_GITHUB_HOST.equalsIgnoreCase(host))) {
            throw invalidUrl("host must be github.com");
        }

        if (uri.getRawQuery() != null || uri.getRawFragment() != null) {
            throw invalidUrl("must not include query parameters or fragments");
        }

        String rawPath = uri.getRawPath();
        if (rawPath == null || !rawPath.startsWith("/")) {
            throw invalidUrl("must match github.com/owner/repo");
        }

        if (rawPath.indexOf('%') >= 0) {
            throw invalidUrl("must not contain percent-encoded characters");
        }

        String path = rawPath.substring(1);
        int end = path.length();
        while (end > 0 && path.charAt(end - 1) == '/') {
            end--;
        }
        path = path.substring(0, end);

        if (path.isEmpty()) {
            throw invalidUrl("must match github.com/owner/repo");
        }

        String[] segments = path.split("/", -1);
        if (segments.length != 2) {
            throw invalidUrl("must contain exactly owner and repository segments");
        }

        String owner = segments[0];
        String name = stripGitSuffix(segments[1]);

        validateSegment(owner, "owner", true);
        validateSegment(name, "repository name", true);

        if (name.toLowerCase(Locale.ROOT).endsWith(GIT_SUFFIX)) {
            throw invalidUrl("repository name must not end with .git");
        }

        String slug = owner.toLowerCase(Locale.ROOT) + "/" + name.toLowerCase(Locale.ROOT);
        String canonicalUrl = "https://github.com/" + owner + "/" + name;

        return new NormalizedRepositoryUrl(owner, name, slug, canonicalUrl);
    }

    /**
     * Strictly validates an {@code owner/repo} slug and returns its canonical lowercase form.
     * Rejects surrounding or internal whitespace, extra slashes, quotes, percent-encoding,
     * traversal segments, and characters outside {@code ^[A-Za-z0-9_.-]+$}.
     *
     * @param rawSlug repository slug in {@code owner/repo} format
     * @return validated lowercase {@code owner/repo} slug
     * @throws ApiException with {@link ErrorCode#INVALID_REPOSITORY_URL} when invalid
     */
    public static String validateSlug(String rawSlug) {
        if (rawSlug == null || rawSlug.isEmpty()) {
            throw invalidSlug("is required");
        }

        if (rawSlug.length() > MAX_SLUG_LENGTH) {
            throw invalidSlug("must not exceed " + MAX_SLUG_LENGTH + " characters");
        }

        if (containsControlOrWhitespace(rawSlug) || rawSlug.indexOf('\\') >= 0) {
            throw invalidSlug("must not contain whitespace, control characters, or backslashes");
        }

        String[] segments = rawSlug.split("/", -1);
        if (segments.length != 2) {
            throw invalidSlug("must match owner/repo");
        }

        String owner = segments[0];
        String name = segments[1];

        validateSegment(owner, "owner", false);
        validateSegment(name, "repository name", false);

        if (name.toLowerCase(Locale.ROOT).endsWith(GIT_SUFFIX)) {
            throw invalidSlug("repository name must not end with .git");
        }

        return owner.toLowerCase(Locale.ROOT) + "/" + name.toLowerCase(Locale.ROOT);
    }

    private static String stripGitSuffix(String segment) {
        if (segment.toLowerCase(Locale.ROOT).endsWith(GIT_SUFFIX)) {
            return segment.substring(0, segment.length() - GIT_SUFFIX.length());
        }
        return segment;
    }

    private static void validateSegment(String segment, String label, boolean isUrl) {
        if (segment.isEmpty()) {
            throw isUrl ? invalidUrl(label + " must not be empty") : invalidSlug(label + " must not be empty");
        }
        if (".".equals(segment) || "..".equals(segment)) {
            throw isUrl
                    ? invalidUrl(label + " must not be a path traversal segment")
                    : invalidSlug(label + " must not be a path traversal segment");
        }
        if (segment.length() > MAX_SEGMENT_LENGTH) {
            throw isUrl
                    ? invalidUrl(label + " must not exceed " + MAX_SEGMENT_LENGTH + " characters")
                    : invalidSlug(label + " must not exceed " + MAX_SEGMENT_LENGTH + " characters");
        }
        if (!SEGMENT_PATTERN.matcher(segment).matches()) {
            throw isUrl
                    ? invalidUrl(label + " contains invalid characters")
                    : invalidSlug(label + " contains invalid characters");
        }
    }

    private static boolean containsControlChar(String value) {
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (ch < 0x20 || ch == 0x7F || Character.isISOControl(ch)) {
                return true;
            }
        }
        return false;
    }

    private static boolean containsControlOrWhitespace(String value) {
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (ch <= 0x20 || ch == 0x7F
                    || Character.isWhitespace(ch)
                    || Character.isSpaceChar(ch)
                    || Character.isISOControl(ch)) {
                return true;
            }
        }
        return false;
    }

    private static ApiException invalidUrl(String reason) {
        return new ApiException(
                ErrorCode.INVALID_REPOSITORY_URL,
                INVALID_URL_MESSAGE,
                Map.of(FIELD_REPOSITORY_URL, reason)
        );
    }

    private static ApiException invalidSlug(String reason) {
        return new ApiException(
                ErrorCode.INVALID_REPOSITORY_URL,
                INVALID_SLUG_MESSAGE,
                Map.of(FIELD_REPOSITORY_SLUG, reason)
        );
    }

    /**
     * Canonical representation of a public GitHub repository URL.
     *
     * @param owner        owner display casing preserved from the input URL
     * @param name         repository name display casing with any single trailing {@code .git} removed
     * @param slug         lowercased canonical {@code owner/repo} identifier
     * @param canonicalUrl normalized {@code https://github.com/{owner}/{name}} URL
     */
    public record NormalizedRepositoryUrl(
            String owner,
            String name,
            String slug,
            String canonicalUrl
    ) {
    }
}
