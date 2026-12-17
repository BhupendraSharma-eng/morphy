package org.morphy.host;

import org.morphy.host.Action;
import org.morphy.host.BeginRequest;
import org.morphy.host.BeginResult;
import org.morphy.host.CancelResult;
import org.morphy.host.Capabilities;
import org.morphy.host.CloseResult;
import org.morphy.host.NodeHandle;
import org.morphy.host.ObserveResult;
import org.morphy.host.PerformResult;
import org.morphy.host.SessionToken;

/**
 * Protocol 1 (contract-only) and Protocol 2 (isolated virtual-display app session).
 * Reason codes match org.morphy.host.Contract.
 */
interface IMorphyHost {
    const int PROTOCOL = 1;
    const int PROTOCOL_VIRTUAL_APP = 2;
    const int REASON_OK = 0;
    const int REASON_DISABLED = 1;
    const int REASON_UNSUPPORTED = 2;
    const int REASON_BUSY = 3;
    const int REASON_DENIED = 4;
    const int REASON_NOT_OWNER = 5;
    const int REASON_STALE = 6;
    const int REASON_EXPIRED = 7;
    const int REASON_CANCELLED = 8;
    const int REASON_DEAD = 9;
    const int REASON_INVALID = 10;
    const int REASON_AMBIGUOUS_UID = 11;
    const int REASON_CROSS_PROFILE = 12;
    const int REASON_NOT_FOUND = 13;
    const int REASON_FENCE_PENDING = 14;
    const int REASON_LIMIT = 15;
    const int REASON_SECURE_WINDOW = 16;
    const int OP_LOOKUP = 1;
    const int OP_VIRTUAL_APP = 2;
    const int ACTION_READ = 1;
    const int ACTION_TAP = 2;
    const int ACTION_LONG_PRESS = 3;
    const int ACTION_TYPE = 4;
    const int ACTION_SCROLL_DOWN = 5;
    const int ACTION_SCROLL_UP = 6;
    const int ACTION_BACK = 7;
    const int ACTION_LAUNCH = 8;
    const int BIT_CONTRACT = 1;
    const int BIT_QUIET_DISPLAY = 2;
    const int BIT_CAPTURE = 4;
    const int BIT_INPUT = 8;
    const int BIT_NETWORK = 16;
    const int BIT_SHELL = 32;
    const int NODE_FLAG_REDACTED = 1;
    const int NODE_FLAG_PASSWORD = 2;
    const int NODE_FLAG_CLICKABLE = 4;
    const int NODE_FLAG_EDITABLE = 8;
    const int NODE_FLAG_SCROLLABLE = 16;
    const int INACTIVITY_MS = 30000;
    const int HARD_DEADLINE_MS = 120000;
    const int MAX_SESSIONS = 1;
    const int MAX_REQUESTS = 32;
    const int MAX_TOMBSTONES = 32;
    const int MAX_PACKAGE_CHARS = 128;
    const int MAX_REQUEST_CHARS = 64;
    const int MAX_HANDLE_CHARS = 64;
    const int MAX_ID_CHARS = 64;
    const int MAX_TEXT_CHARS = 1024;
    const int MIN_APP_UID = 10000;

    Capabilities capabilities();
    BeginResult begin(in BeginRequest request, IBinder deathToken);
    ObserveResult observe(in SessionToken session);
    PerformResult perform(in SessionToken session, int generation, in NodeHandle handle,
            in Action action, String requestId);
    CancelResult cancel(in SessionToken session);
    CloseResult close(in SessionToken session);
}
