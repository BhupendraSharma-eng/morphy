package org.morphy.host;

import android.view.Surface;
import org.morphy.host.ICatalogInspectionCallback;

// Opt-in read-only inspection of the synthetic catalog fixture.
// ICatalogPilot and IMorphyHost are unchanged. Bind CatalogPilotService
// with action org.morphy.host.action.INSPECT. Any other bind returns ICatalogPilot.
interface ICatalogInspection {
    const int VERSION = 1;
    const int OK = 0;
    const int DENIED = 1;
    const int BUSY = 2;
    const int INVALID = 3;
    const int CANCELLED = 4;
    const int UNAVAILABLE = 5;
    // Reserved so 0..7 match ICatalogPilot. inspect never returns this.
    const int NO_DATE = 6;
    const int TIMEOUT = 7;
    const int REVOKED = 8;

    int version();
    int inspect(String requestId, String sku, in Surface surface, ICatalogInspectionCallback callback);
    int stop(String requestId);
}
