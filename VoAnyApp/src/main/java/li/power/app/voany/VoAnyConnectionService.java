package li.power.app.voany;

import android.net.Uri;
import android.telecom.*;
import org.voany.android.ims.ImsController;
import org.voany.android.ims.OutgoingCall;
import org.voany.lib.*;

/**
 * Handles both system-managed (native Phone / InCallUI) and self-managed (in-app) VoAny calls.
 */
public final class VoAnyConnectionService extends ConnectionService {

    private boolean isSelfManaged(PhoneAccountHandle manager, ConnectionRequest request) {
        PhoneAccountHandle handle = request != null && request.getAccountHandle() != null
                ? request.getAccountHandle() : manager;
        return TelecomBridge.selfAccount().equals(handle);
    }

    @Override
    public Connection onCreateOutgoingConnection(PhoneAccountHandle manager, ConnectionRequest request) {
        if (!VoAny.ready()) {
            String msg = VoAny.isMigrating() ? "VoAny is switching networks" : "VoAny IMS is not ready";
            return Connection.createFailedConnection(new DisconnectCause(DisconnectCause.ERROR, msg));
        }
        if (TelecomBridge.connection != null) {
            return Connection.createFailedConnection(new DisconnectCause(DisconnectCause.BUSY, "Another VoAny call is active"));
        }
        VoAnyConnection c = null;
        try {
            Uri uri = request.getAddress();
            if (uri == null || uri.getSchemeSpecificPart() == null) {
                throw new IllegalArgumentException("Missing phone number");
            }
            String number = uri.getSchemeSpecificPart().replaceAll("[\\s\\-()]", "");
            OutgoingCall.target(number, "ims.example");
            boolean selfManaged = isSelfManaged(manager, request);
            String name = ContactLookup.resolve(this, number);

            VoAnyService.beginCallForeground();
            c = new VoAnyConnection(selfManaged, false, number, name);
            c.setAddress(Uri.fromParts("tel", number, null), TelecomManager.PRESENTATION_ALLOWED);
            c.setInitializing();
            c.setDialing();
            TelecomBridge.connection = c;
            TelecomBridge.notifyObservers();

            VoAny.dial(number);
            return c;
        } catch (Exception e) {
            if (c != null) {
                c.finish(DisconnectCause.ERROR, e.getMessage());
            } else {
                VoAnyService.endCallForeground();
            }
            return Connection.createFailedConnection(new DisconnectCause(DisconnectCause.ERROR, e.getMessage()));
        }
    }

    @Override
    public Connection onCreateIncomingConnection(PhoneAccountHandle manager, ConnectionRequest request) {
        if (!VoAny.ready() || !ImsController.canAnswer() || TelecomBridge.connection != null) {
            VoAny.reject();
            return Connection.createFailedConnection(new DisconnectCause(DisconnectCause.MISSED));
        }
        Uri address = request.getAddress();
        if (address == null && request.getExtras() != null) {
            address = request.getExtras().getParcelable(TelecomManager.EXTRA_INCOMING_CALL_ADDRESS);
        }
        String number = address == null ? "" : address.getSchemeSpecificPart();
        String name = ContactLookup.resolve(this, number);
        boolean selfManaged = isSelfManaged(manager, request);

        VoAnyConnection c = new VoAnyConnection(selfManaged, true, number, name);
        c.setAddress(address, address == null ? TelecomManager.PRESENTATION_UNKNOWN : TelecomManager.PRESENTATION_ALLOWED);
        c.setRinging();
        TelecomBridge.connection = c;
        TelecomBridge.notifyObservers();
        return c;
    }

    @Override
    public void onCreateIncomingConnectionFailed(PhoneAccountHandle manager, ConnectionRequest request) {
        VoAny.reject();
    }

    @Override
    public void onCreateOutgoingConnectionFailed(PhoneAccountHandle manager, ConnectionRequest request) {
        VoAny.hangup();
    }

    public void onCreateConnectionComplete(Connection connection) {
        if (connection instanceof VoAnyConnection) {
            VoAnyConnection call = (VoAnyConnection) connection;
            // Only self-managed calls use app-owned CallActivity & CallStyle notification.
            // System-managed calls are rendered natively by Android's system InCallUI!
            if (call.selfManaged) {
                CallPresentation.update(call, false);
                if (call.getState() == Connection.STATE_DIALING) {
                    CallPresentation.open();
                }
            }
        }
    }
}
