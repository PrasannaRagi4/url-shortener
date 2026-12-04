package com.url.orchestrator.pipeline;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The URL shortener's architecture, as the agents understand it: which requirement
 * vocabulary maps to which component, where that component lives, how risky a change to it
 * is, and in what order components must change. This is the codebase knowledge that keeps
 * decomposition and impact analysis grounded in the real module boundaries.
 */
public enum Components {

    DB_MIGRATION(0, true, "migration|schema|column|table|index|backfill|persist",
            "src/main/resources/db/migration/", "/domain/", "/repo/"),
    SECURITY(1, true, "owner|ownership|auth|api key|api-key|permission|forbidden|credential|ssrf|rate limit",
            "/security/", "ApiKey", "AuthMode"),
    CACHE(1, false, "cache|redis|ttl", "LinkCache"),
    ANALYTICS(2, false, "click|stats|statistic|analytics|referrer|performing|performance|report",
            "/analytics/", "ClickDaily", "ClickRollup", "LinkStatsResponse"),
    REDIRECT(2, false, "redirect|resolve|follow|302|410|expire|expiry", "RedirectController", "ExpirySweeper"),
    LINK_CORE(2, false, "create|shorten|alias|short code|idempotenc", "LinkService", "LinkWriter", "ShortCodeGenerator", "UrlValidator"),
    WEB_API(3, false, "endpoint|api|http|header|status code|request|response|json",
            "/web/", "GlobalExceptionHandler"),
    DOCS(4, false, "document|readme|adr|docs", "README.md", "docs/");

    private final int order;
    private final boolean protectedArea;
    private final Pattern vocabulary;
    private final List<String> pathHints;

    Components(int order, boolean protectedArea, String vocabulary, String... pathHints) {
        this.order = order;
        this.protectedArea = protectedArea;
        this.vocabulary = Pattern.compile("\\b(" + vocabulary + ")", Pattern.CASE_INSENSITIVE);
        this.pathHints = List.of(pathHints);
    }

    /** Lower order changes first: schema before the code that uses it, code before docs. */
    public int order() {
        return order;
    }

    /** Changes here need change-control approval and a security review. */
    public boolean isProtected() {
        return protectedArea;
    }

    public boolean matchesPath(String relativePath) {
        String p = relativePath.replace('\\', '/');
        return pathHints.stream().anyMatch(p::contains);
    }

    public static Set<Components> classify(String text) {
        Set<Components> out = new LinkedHashSet<>();
        if (text == null) {
            return out;
        }
        for (Components c : values()) {
            if (c.vocabulary.matcher(text).find()) {
                out.add(c);
            }
        }
        return out;
    }

    public String risk() {
        return switch (this) {
            case DB_MIGRATION -> "Schema change on a hot table: must be additive (expand/migrate/contract); a locking or destructive migration is an outage.";
            case SECURITY -> "Authorisation or abuse-control change: a plausible-looking error is a breach. Truth-table tests required.";
            case CACHE -> "Stale or negative cache entries can serve wrong answers; eviction order on write matters.";
            case ANALYTICS -> "Must stay off the redirect hot path; counts are eventually consistent and lossy by design.";
            case REDIRECT -> "Hot path: latency regression or wrong status (404 vs 410) breaks every printed link.";
            case LINK_CORE -> "Uniqueness and idempotency are enforced by the database; retries need a fresh transaction.";
            case WEB_API -> "Public contract: additive changes only; error envelope codes are part of the API.";
            case DOCS -> "Docs drifting from behaviour misleads operators during incidents.";
        };
    }

    public static List<Components> ordered(Set<Components> set) {
        List<Components> l = new ArrayList<>(set);
        l.sort((a, b) -> a.order != b.order ? Integer.compare(a.order, b.order) : a.compareTo(b));
        return l;
    }

    public String label() {
        return name().toLowerCase(Locale.ROOT).replace('_', '-');
    }
}
