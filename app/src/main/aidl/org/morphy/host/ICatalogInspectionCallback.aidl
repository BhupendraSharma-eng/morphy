package org.morphy.host;

// One terminal notice for an inspection that already returned OK.
// No item, date, or pixels. The surface is the only view of the fixture.
oneway interface ICatalogInspectionCallback {
    void finished(String requestId, int status);
}
