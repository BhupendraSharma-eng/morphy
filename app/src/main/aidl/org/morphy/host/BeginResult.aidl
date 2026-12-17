package org.morphy.host;

parcelable BeginResult {
    int status;
    String sessionId;
    long grantedDeadlineMs;
    long inactivityMs;
    int operation;
    int displayId;
}
