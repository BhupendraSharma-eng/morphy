package org.morphy.host;

import org.morphy.host.Node;

parcelable ObserveResult {
    int status;
    int generation;
    int geometryRevision;
    int width;
    int height;
    int dpi;
    boolean captureEnabled;
    Node[] nodes;
    String foregroundPackage;
    boolean secureWindow;
}
