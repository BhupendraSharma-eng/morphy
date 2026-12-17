package org.morphy.host;

parcelable Capabilities {
    int status;
    int protocolMin;
    int protocolMax;
    int buildSupport;
    int disabledCapabilities;
    int[] operations;
    int[] reasonCodes;
}
