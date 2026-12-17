package org.morphy.host;

parcelable BeginRequest {
    int protocol;
    String targetPackage;
    long targetVersionCode;
    int operation;
    long deadlineBudgetMs;
}
