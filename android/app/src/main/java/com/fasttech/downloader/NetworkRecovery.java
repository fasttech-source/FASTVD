package com.fasttech.downloader;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class NetworkRecovery {
    private static final Pattern TRANSIENT = Pattern.compile(
        "timed?\\s*out|(?:read|socket|connection)?timeout(?:error)?\\b|network is (?:unreachable|down)"
        + "|unreachable host|no route to host|failed to (?:resolve|establish a new connection)|getaddrinfo"
        + "|name or service not known|temporary failure in name resolution|connection (?:reset|refused|aborted|closed|lost)"
        + "|remote end closed|incompleteread|broken pipe|socket hang up|winerror\\s+100(?:50|51|52|53|54|60|65)"
        + "|\\b11001\\b|\\bE(?:AI_AGAIN|HOSTUNREACH|NETUNREACH|CONNRESET|CONNREFUSED|TIMEDOUT)\\b"
        + "|HTTP Error (?:408|500|502|503|504)\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern PERMANENT = Pattern.compile(
        "HTTP Error (?:40[134]|429)\\b|certificate verify failed|DRM[ -]protected|DRM protection"
        + "|Aparat has disabled downloads|Unsupported URL|No video formats found|Requested format is not available"
        + "|sign[ -]?in|login required|authentication required", Pattern.CASE_INSENSITIVE);
    private static final Pattern AUTH = Pattern.compile(
        "HTTP Error 40[13]\\b|sign[ -]?in|login required|authentication required|requires a password", Pattern.CASE_INSENSITIVE);
    private static final Pattern ERROR = Pattern.compile("^ERROR:[ \\t]*\\S[^\\r\\n]*", Pattern.MULTILINE);

    private static String lastError(String detail) {
        Matcher lines = ERROR.matcher(detail);
        String fatal = detail;
        while (lines.find()) fatal = lines.group();
        return fatal;
    }

    static boolean accessDenied(String detail) {
        return AUTH.matcher(lastError(detail)).find();
    }

    static boolean retryable(String detail) {
        return !PERMANENT.matcher(lastError(detail)).find() && TRANSIENT.matcher(detail).find();
    }

    static long delay(int failures) {
        return Math.min(30_000L, 2_000L << Math.min(4, Math.max(0, failures)));
    }

    private NetworkRecovery() {}
}
