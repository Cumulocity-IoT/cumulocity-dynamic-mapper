/*
 * Copyright (c) 2022-2026 Cumulocity GmbH.
 *
 * SPDX-License-Identifier: Apache-2.0
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *       http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 *
 *  @authors Christof Strack, Stefan Witschel
 *
 */

package dynamic.mapper.connector.httppolling;

import static com.dashjoin.jsonata.Jsonata.jsonata;

import java.net.URI;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;

import com.dashjoin.jsonata.json.Json;

/**
 * Stateless request/response helpers for {@link HttpPollingConnector}: config validation,
 * query-parameter composition, and pagination/cursor extraction from a poll response. Every
 * method here is a pure function of its arguments — no field on {@link HttpPollingConnector}
 * (scheduling state, failure counters, in-flight guards) is read or touched — which is what
 * keeps this class safe to unit-test directly, without reflection or a partially-wired connector
 * instance, and safe to reason about in isolation from the connector's concurrency-sensitive
 * state. See {@code docs/feature/connector-http-polling.md} for the feature-level behavior these
 * methods implement.
 */
final class HttpPollingRequestHelper {

    /** Default {@code maxPagesPerPoll} when not configured or invalid. */
    static final int DEFAULT_MAX_PAGES_PER_POLL = 20;

    /** Default {@code pageStartValue} for {@code PageNumber} pagination mode. */
    static final long DEFAULT_PAGE_START_VALUE = 1L;

    /** One RFC 8288 link-value: {@code <target>} followed by its parameters, up to the next
     * {@code <}. Splitting on commas instead would break targets that contain one. */
    private static final Pattern LINK_VALUE_PATTERN = Pattern.compile("<([^>]*)>([^<]*)");

    /** The {@code rel} parameter, quoted or bare, wherever it sits among the parameters. */
    private static final Pattern REL_PARAM_PATTERN = Pattern.compile(
            ";\\s*rel\\s*=\\s*(?:\"([^\"]*)\"|([^;,\\s]+))", Pattern.CASE_INSENSITIVE);

    private HttpPollingRequestHelper() {
        // static helpers only
    }

    /**
     * Validates the connector-specific properties: {@code url} required; {@code pollIntervalSeconds}
     * (if set) at or above {@code minPollIntervalSeconds}; Basic/Bearer auth credentials complete
     * when selected; {@code cursorParam}/{@code cursorExtractionExpression} either both set or both
     * empty; pagination mode requirements ({@code pageParam} for {@code NextFieldInBody}/
     * {@code PageNumber}, {@code nextPageExpression} additionally for {@code NextFieldInBody}).
     * Also logs (but does not reject) an advisory warning when {@code cursorParam} is combined
     * with {@code paginationMode=NextLinkHeader} — see the note on that combination below.
     */
    static boolean isConfigValid(Map<String, Object> properties, long minPollIntervalSeconds,
            String tenant, Logger log) {
        if (properties == null) {
            return false;
        }

        String url = (String) properties.get("url");
        if (StringUtils.isEmpty(url)) {
            return false;
        }

        Object pollIntervalRaw = properties.get("pollIntervalSeconds");
        if (pollIntervalRaw != null) {
            try {
                long pollIntervalSeconds = Long.parseLong(pollIntervalRaw.toString());
                if (pollIntervalSeconds < minPollIntervalSeconds) {
                    log.warn("{} - pollIntervalSeconds {} is below the enforced minimum of {}s", tenant,
                            pollIntervalSeconds, minPollIntervalSeconds);
                    return false;
                }
            } catch (NumberFormatException e) {
                log.warn("{} - Invalid pollIntervalSeconds value '{}', ignoring", tenant, pollIntervalRaw);
            }
        }

        String authentication = (String) properties.get("authentication");
        String user = (String) properties.get("user");
        String password = (String) properties.get("password");
        String token = (String) properties.get("token");

        if ("Basic".equalsIgnoreCase(authentication)) {
            if (StringUtils.isEmpty(user) || StringUtils.isEmpty(password)) {
                return false;
            }
        } else if ("Bearer".equalsIgnoreCase(authentication)) {
            if (StringUtils.isEmpty(token)) {
                return false;
            }
        }

        String cursorParam = (String) properties.get("cursorParam");
        String cursorExtractionExpression = (String) properties.get("cursorExtractionExpression");
        if (StringUtils.isEmpty(cursorParam) != StringUtils.isEmpty(cursorExtractionExpression)) {
            log.warn("{} - incremental fetch requires both cursorParam and cursorExtractionExpression", tenant);
            return false;
        }

        String paginationMode = (String) properties.get("paginationMode");
        String pageParam = (String) properties.get("pageParam");
        String nextPageExpression = (String) properties.get("nextPageExpression");
        if ("NextFieldInBody".equals(paginationMode)) {
            if (StringUtils.isEmpty(pageParam) || StringUtils.isEmpty(nextPageExpression)) {
                log.warn("{} - paginationMode NextFieldInBody requires both pageParam and " +
                        "nextPageExpression to be set", tenant);
                return false;
            }
        } else if ("PageNumber".equals(paginationMode)) {
            if (StringUtils.isEmpty(pageParam)) {
                log.warn("{} - paginationMode PageNumber requires pageParam to be set", tenant);
                return false;
            }
        }

        // Advisory only, not rejected: combining the two is a real, working configuration for the
        // first page of every poll cycle — cursorParam is only ever bypassed for a NextLinkHeader
        // cycle's page 2 onward, once pagination switches to following the server's own absolute
        // next-page URI (deliberate: that URL is authoritative for the API's own pagination, see
        // the "Gotchas" note in docs/feature/connector-http-polling.md). Silent unless flagged
        // here, since nothing about it fails outright — the connector would otherwise just quietly
        // stop sending a cursor value the operator configured, past page 1 of every cycle.
        if (StringUtils.isNotEmpty(cursorParam) && "NextLinkHeader".equals(paginationMode)) {
            log.warn("{} - cursorParam [{}] is combined with paginationMode=NextLinkHeader: it will only be " +
                    "sent on each cycle's first page — pages 2+ follow the server-provided next-page URL, " +
                    "which bypasses cursorParam entirely for the rest of that cycle", tenant, cursorParam);
        }

        return true;
    }

    /**
     * Normalizes a mapping topic into a URI path segment: exactly one leading {@code /}, no
     * duplicate slashes when joined onto a trailing-slash-stripped base URL. {@code "devices/x"}
     * and {@code "/devices/x"} both become {@code "/devices/x"}.
     */
    static String topicPath(String topic) {
        return topic.startsWith("/") ? topic : "/" + topic;
    }

    /**
     * Runtime counterpart of {@link #isConfigValid}'s pagination checks: without a
     * {@code pageParam} (and, for {@code NextFieldInBody}, a {@code nextPageExpression}), the
     * connector cannot actually tell the server which page to fetch next, so every "page" request
     * would be identical to the first.
     */
    static boolean isPaginationRuntimeConfigValid(String paginationMode, String pageParam,
            String nextPageExpression) {
        if ("None".equals(paginationMode) || "NextLinkHeader".equals(paginationMode)) {
            return true;
        }
        if (StringUtils.isEmpty(pageParam)) {
            return false;
        }
        if ("NextFieldInBody".equals(paginationMode)) {
            return StringUtils.isNotEmpty(nextPageExpression);
        }
        return true;
    }

    /**
     * Composes the query parameters for one page request: the incremental-fetch cursor (if
     * configured, independent of pagination — the two features combine freely) plus, for
     * {@code NextFieldInBody}/{@code PageNumber} modes, the current page token/number under
     * {@code pageParam}. {@code NextLinkHeader} mode contributes nothing here — its continuation
     * is the absolute URI the caller hits directly instead.
     */
    static Map<String, String> buildQueryParams(String cursor, String cursorParam, String paginationMode,
            String pageParam, String pageParamValue) {
        Map<String, String> params = new LinkedHashMap<>();
        if (StringUtils.isNotEmpty(cursorParam) && cursor != null) {
            params.put(cursorParam, cursor);
        }
        if (("NextFieldInBody".equals(paginationMode) || "PageNumber".equals(paginationMode))
                && pageParamValue != null && StringUtils.isNotEmpty(pageParam)) {
            params.put(pageParam, pageParamValue);
        }
        return params;
    }

    /** Parses an RFC 5988 {@code Link} header for the {@code rel="next"} entry. */
    static URI extractNextLinkUri(ResponseEntity<String> response, String tenant, Logger log) {
        List<String> linkHeaders = response.getHeaders().get(HttpHeaders.LINK);
        if (linkHeaders == null) {
            return null;
        }
        for (String headerValue : linkHeaders) {
            Matcher links = LINK_VALUE_PATTERN.matcher(headerValue);
            while (links.find()) {
                Matcher rel = REL_PARAM_PATTERN.matcher(links.group(2));
                if (!rel.find()) {
                    continue;
                }
                String relTypes = rel.group(1) != null ? rel.group(1) : rel.group(2);
                // rel may hold several space-separated types, e.g. rel="next last"
                if (!Arrays.asList(relTypes.toLowerCase().split("\\s+")).contains("next")) {
                    continue;
                }
                try {
                    return URI.create(links.group(1).trim());
                } catch (IllegalArgumentException e) {
                    log.warn("{} - Ignoring unparsable next-page Link header value: {}", tenant, links.group(1));
                    return null;
                }
            }
        }
        return null;
    }

    /**
     * Resolves a server-provided next-page URI against the connector's base URL and accepts it only
     * if it has the same scheme, host, and port. The poll client sends the configured credentials
     * with every request, so following a Link header to another host would leak them (and bypass
     * the base URL's outbound validation). Relative references are resolved against the URL of the
     * request that produced the response (RFC 8288), and the origin is checked against the base URL.
     *
     * @param requestUri the URL of the request whose response carried the link
     * @return the absolute URI, or {@code null} if {@code next} is null or points elsewhere
     */
    static URI resolveSameOrigin(URI next, URI requestUri, String baseUrl, String tenant, Logger log) {
        if (next == null) {
            return null;
        }
        URI base = URI.create(baseUrl.endsWith("/") ? baseUrl : baseUrl + "/");
        URI resolved = resolveReference(requestUri, next);
        if (!Objects.equals(base.getScheme(), resolved.getScheme())
                || !Objects.equals(base.getHost(), resolved.getHost())
                || effectivePort(base) != effectivePort(resolved)) {
            log.warn("{} - Ignoring next-page Link to a different origin: {}", tenant, resolved);
            return null;
        }
        return resolved;
    }

    /**
     * {@link URI#resolve(URI)} drops the last path segment for a query-only reference such as
     * {@code ?page=2}; RFC 3986 keeps the base path and replaces only the query.
     */
    private static URI resolveReference(URI requestUri, URI next) {
        if (next.getScheme() == null && next.getRawAuthority() == null
                && (next.getRawPath() == null || next.getRawPath().isEmpty()) && next.getRawQuery() != null) {
            return URI.create(requestUri.getScheme() + "://" + requestUri.getRawAuthority()
                    + requestUri.getRawPath() + "?" + next.getRawQuery());
        }
        return requestUri.resolve(next);
    }

    private static int effectivePort(URI uri) {
        if (uri.getPort() != -1) {
            return uri.getPort();
        }
        return "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
    }

    /** Evaluates {@code nextPageExpression} (JSONata) against the response body. */
    static String extractNextPageToken(String responseBody, String nextPageExpression, String tenant, Logger log) {
        if (StringUtils.isEmpty(nextPageExpression) || StringUtils.isEmpty(responseBody)) {
            return null;
        }
        return evaluateJsonataToString(nextPageExpression, responseBody, tenant, log, "nextPageExpression");
    }

    /**
     * {@code PageNumber} mode's per-page classification: a genuinely empty JSON array/object body
     * is the mode's normal stop condition ({@link #EMPTY}); anything else JSON-shaped keeps
     * paginating ({@link #NON_EMPTY}); a body that isn't valid JSON at all ({@link #UNPARSABLE})
     * means the response doesn't match what {@code PageNumber} mode expects, and the caller must
     * fail the poll outright rather than silently treating it as "keep going" or "stop here" —
     * see {@link #classifyPage}.
     */
    enum PageStatus { EMPTY, NON_EMPTY, UNPARSABLE }

    /**
     * Classifies one {@code PageNumber}-mode response body. {@code UNPARSABLE} is deliberately
     * not folded into {@code NON_EMPTY} (fixed 2026-09-23) — the earlier boolean {@code isEmptyPage}
     * treated an unparsable body as non-empty so pagination would "keep going", which for a
     * misconfigured {@code paginationMode=PageNumber} against a non-paginated, non-JSON, or
     * differently-shaped API meant silently paging all the way to {@code maxPagesPerPoll} (relying
     * on an unrelated safety cap to eventually stop it) instead of failing fast on page 1 with a
     * clear cause. The caller now throws a {@code ConnectorException} on {@code UNPARSABLE},
     * routing through the same {@code handlePollFailure} backoff/logging path as any other poll
     * failure.
     */
    static PageStatus classifyPage(String responseBody) {
        if (StringUtils.isBlank(responseBody)) {
            return PageStatus.EMPTY;
        }
        try {
            Object parsed = Json.parseJson(responseBody);
            if (parsed instanceof Collection<?> collection) {
                return collection.isEmpty() ? PageStatus.EMPTY : PageStatus.NON_EMPTY;
            }
            if (parsed instanceof Map<?, ?> map) {
                return map.isEmpty() ? PageStatus.EMPTY : PageStatus.NON_EMPTY;
            }
            // Valid JSON, but neither an array nor an object (e.g. a bare number/string/boolean) —
            // not what PageNumber mode expects either; treat the same as unparsable.
            return PageStatus.UNPARSABLE;
        } catch (Exception e) {
            return PageStatus.UNPARSABLE;
        }
    }

    /**
     * Evaluates a JSONata {@code expression} against a JSON response body and returns the result
     * as a string, or {@code null} if the body is empty, evaluation fails, or the result is
     * {@code null} — shared by cursor extraction ({@code cursorExtractionExpression}) and
     * next-page-token extraction ({@code nextPageExpression}), which differ only in which
     * property they're evaluating (used purely for the log message on failure).
     */
    static String evaluateJsonataToString(String expression, String responseBody, String tenant, Logger log,
            String propertyNameForLogging) {
        if (StringUtils.isEmpty(expression) || StringUtils.isEmpty(responseBody)) {
            return null;
        }
        try {
            Object parsed = Json.parseJson(responseBody);
            Object extracted = jsonata(expression).evaluate(parsed);
            return extracted != null ? extracted.toString() : null;
        } catch (Exception e) {
            log.warn("{} - Failed to evaluate {} [{}]: {}", tenant, propertyNameForLogging, expression,
                    e.getMessage());
            return null;
        }
    }

    /** Parses {@code maxPagesPerPoll}, falling back to {@link #DEFAULT_MAX_PAGES_PER_POLL} for a
     * missing, non-numeric, or non-positive value. */
    static int getMaxPagesPerPoll(Object rawValue) {
        if (rawValue == null) {
            return DEFAULT_MAX_PAGES_PER_POLL;
        }
        try {
            int parsed = Integer.parseInt(rawValue.toString());
            return parsed > 0 ? parsed : DEFAULT_MAX_PAGES_PER_POLL;
        } catch (NumberFormatException e) {
            return DEFAULT_MAX_PAGES_PER_POLL;
        }
    }

    /** Parses {@code pageStartValue}, falling back to {@link #DEFAULT_PAGE_START_VALUE} for a
     * missing or non-numeric value. */
    static String readPageStartValue(Object rawValue) {
        if (rawValue == null) {
            return String.valueOf(DEFAULT_PAGE_START_VALUE);
        }
        try {
            return String.valueOf(Long.parseLong(rawValue.toString()));
        } catch (NumberFormatException e) {
            return String.valueOf(DEFAULT_PAGE_START_VALUE);
        }
    }
}
