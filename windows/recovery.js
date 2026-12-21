'use strict';

const transient = /(?:timed?\s*out|(?:read|socket|connection)?timeout(?:error)?\b|network is (?:unreachable|down)|unreachable host|no route to host|failed to (?:resolve|establish a new connection)|getaddrinfo|name or service not known|temporary failure in name resolution|connection (?:reset|refused|aborted|closed|lost)|remote end closed|incompleteread|broken pipe|socket hang up|winerror\s+100(?:50|51|52|53|54|60|65)|\b11001\b|\bE(?:AI_AGAIN|HOSTUNREACH|NETUNREACH|CONNRESET|CONNREFUSED|TIMEDOUT)\b|HTTP Error (?:408|500|502|503|504)\b)/i;
const permanent = /(?:HTTP Error (?:40[134]|429)\b|certificate verify failed|DRM[ -]protected|DRM protection|Aparat has disabled downloads|Unsupported URL|No video formats found|Requested format is not available|sign[ -]?in|login required|authentication required)/i;
const auth = /(?:HTTP Error 40[13]\b|sign[ -]?in|login required|authentication required|requires a password)/i;

function lastError(detail) {
  return detail.split(/\r?\n/).findLast(line => /^ERROR:\s*\S/.test(line)) || detail;
}

function accessFailure(detail) {
  return auth.test(lastError(detail));
}

function networkFailure(detail) {
  return !permanent.test(lastError(detail)) && transient.test(detail);
}

function retryDelay(failures) {
  return Math.min(30000, 2000 * 2 ** Math.min(4, failures));
}

module.exports = {accessFailure, networkFailure, retryDelay};
