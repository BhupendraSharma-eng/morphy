package org.morphy.host;

// Exactly one terminal outcome for an accepted lookup, unless the client dies.
oneway interface ICatalogCallback {
    void finished(String requestId, int status, String item, String returnBy);
}
