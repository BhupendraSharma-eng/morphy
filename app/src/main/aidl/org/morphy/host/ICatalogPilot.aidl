package org.morphy.host;

import org.morphy.host.ICatalogCallback;

// Debug-only offline catalog. No general app control or model-supplied commands.
interface ICatalogPilot {
    const int VERSION = 1;
    const int OK = 0;
    const int DENIED = 1;
    const int BUSY = 2;
    const int INVALID = 3;
    const int CANCELLED = 4;
    const int UNAVAILABLE = 5;
    const int NO_DATE = 6;
    const int TIMEOUT = 7;
    int version();
    int lookup(String requestId, String sku, ICatalogCallback callback);
    int cancel(String requestId);
}
