package org.voany.android.ims;

import org.voany.android.sip.SipMessage;
import org.w3c.dom.*;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;

/**
 * 3GPP TS 24.229 Section 5.1.1.3 & RFC 3680 application/reginfo+xml + RFC 6665 Subscription-State parser.
 */
public final class RegEventParser {
    public enum Action {
        NONE,
        SHORTENED,
        RE_REGISTER,
        UNREGISTERED
    }

    public static final class Outcome {
        public final Action action;
        public final int shortenedExpires;
        public final boolean resubscribe;
        public final int retryAfterSeconds;
        public final String summary;

        Outcome(Action action, int shortenedExpires, boolean resubscribe, int retryAfterSeconds, String summary) {
            this.action = action;
            this.shortenedExpires = shortenedExpires;
            this.resubscribe = resubscribe;
            this.retryAfterSeconds = retryAfterSeconds;
            this.summary = summary;
        }
    }

    public static Outcome evaluate(SipMessage notify, String ownContactUri, String ownInstanceId) {
        boolean resubscribe = false;
        int retryAfter = 0;
        String subState = notify.first("Subscription-State");
        if (subState != null) {
            String base = subState.split(";", 2)[0].trim().toLowerCase(Locale.ROOT);
            if ("terminated".equals(base)) {
                String reason = SipMessage.parameter(subState, "reason");
                String r = reason == null ? "" : reason.toLowerCase(Locale.ROOT);
                if (r.isEmpty() || "deactivated".equals(r) || "timeout".equals(r) || "probation".equals(r)) {
                    resubscribe = true;
                }
                String retry = SipMessage.parameter(subState, "retry-after");
                if (retry != null) {
                    try { retryAfter = Math.max(0, Integer.parseInt(retry.trim())); }
                    catch (NumberFormatException ignored) {}
                }
            }
        }

        if (notify.body == null || notify.body.length == 0) {
            return new Outcome(Action.NONE, -1, resubscribe, retryAfter,
                    resubscribe ? "reg subscription terminated" : "reg NOTIFY (empty)");
        }

        try {
            Document doc = parseSafeXml(notify.body);
            Element root = doc.getDocumentElement();
            if (root == null || !"reginfo".equalsIgnoreCase(localName(root))) {
                return new Outcome(Action.NONE, -1, resubscribe, retryAfter, "reg NOTIFY (non-reginfo)");
            }
            NodeList regs = root.getElementsByTagName("*");
            Action action = Action.NONE;
            int shortened = -1;
            String detail = "active";

            int matchedContacts = 0;
            int totalContacts = 0;
            Action fallbackAction = Action.NONE;
            int fallbackShortened = -1;
            String fallbackDetail = "active";
            boolean anyTerminatedRegistration = false;

            for (int i = 0; i < regs.getLength(); i++) {
                Element el = (Element) regs.item(i);
                String name = localName(el);
                if ("registration".equalsIgnoreCase(name)) {
                    String regState = el.getAttribute("state");
                    if ("terminated".equalsIgnoreCase(regState)) {
                        anyTerminatedRegistration = true;
                    }
                } else if ("contact".equalsIgnoreCase(name)) {
                    totalContacts++;
                    String cState = el.getAttribute("state").trim().toLowerCase(Locale.ROOT);
                    String cEvent = el.getAttribute("event").trim().toLowerCase(Locale.ROOT);
                    int expires = parseExpires(el.getAttribute("expires"));
                    boolean matches = matchesOwnContact(el, ownContactUri, ownInstanceId);

                    Action candidate = classifyContact(cState, cEvent, expires);
                    String candidateDetail = cState + "/" + (cEvent.isEmpty() ? "none" : cEvent)
                            + (expires >= 0 ? " expires=" + expires + "s" : "");

                    if (matches) {
                        matchedContacts++;
                        if (severity(candidate) > severity(action)
                                || (candidate == Action.SHORTENED && action == Action.SHORTENED
                                && expires >= 0 && (shortened < 0 || expires < shortened))) {
                            action = candidate;
                            shortened = candidate == Action.SHORTENED ? expires : shortened;
                            detail = candidateDetail;
                        }
                    } else if (severity(candidate) > severity(fallbackAction)
                            || (candidate == Action.SHORTENED && fallbackAction == Action.SHORTENED
                            && expires >= 0 && (fallbackShortened < 0 || expires < fallbackShortened))) {
                        fallbackAction = candidate;
                        fallbackShortened = candidate == Action.SHORTENED ? expires : fallbackShortened;
                        fallbackDetail = candidateDetail;
                    }
                }
            }

            // If XML didn't carry a matching contact URI/instanceId (e.g., server rewrote contact URI),
            // apply single-contact registration status per TS 24.229 Section 5.1.1.3.
            if (matchedContacts == 0) {
                if (totalContacts == 1) {
                    action = fallbackAction;
                    shortened = fallbackShortened;
                    detail = fallbackDetail;
                } else if (totalContacts == 0 && anyTerminatedRegistration) {
                    action = Action.UNREGISTERED;
                    detail = "registration terminated";
                }
            }

            return new Outcome(action, shortened, resubscribe, retryAfter, "reg NOTIFY: " + detail);
        } catch (Exception e) {
            return new Outcome(Action.NONE, -1, resubscribe, retryAfter, "reg NOTIFY (unparsed XML)");
        }
    }

    private static Action classifyContact(String state, String event, int expires) {
        if ("terminated".equals(state)) {
            if ("deactivated".equals(event) || "expired".equals(event) || "probation".equals(event)) {
                return Action.RE_REGISTER;
            }
            if ("rejected".equals(event) || "unregistered".equals(event)) {
                return Action.UNREGISTERED;
            }
            return Action.RE_REGISTER;
        }
        if ("active".equals(state) && "shortened".equals(event) && expires >= 0) {
            return expires == 0 ? Action.RE_REGISTER : Action.SHORTENED;
        }
        return Action.NONE;
    }

    private static int severity(Action a) {
        switch (a) {
            case UNREGISTERED: return 3;
            case RE_REGISTER: return 2;
            case SHORTENED: return 1;
            default: return 0;
        }
    }

    private static boolean matchesOwnContact(Element contact, String ownContactUri, String ownInstanceId) {
        NodeList children = contact.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node child = children.item(i);
            if (!(child instanceof Element)) continue;
            Element e = (Element) child;
            String tag = localName(e);
            if ("uri".equalsIgnoreCase(tag) && ownContactUri != null && !ownContactUri.isEmpty()) {
                String uri = e.getTextContent() == null ? "" : e.getTextContent().trim();
                if (uri.equalsIgnoreCase(ownContactUri)) return true;
            } else if ("unknown-param".equalsIgnoreCase(tag) && ownInstanceId != null && !ownInstanceId.isEmpty()) {
                String pname = e.getAttribute("name");
                if ("+sip.instance".equalsIgnoreCase(pname)) {
                    String val = e.getTextContent() == null ? "" : e.getTextContent();
                    if (val.toLowerCase(Locale.ROOT).contains(ownInstanceId.toLowerCase(Locale.ROOT))) return true;
                }
            }
        }
        return false;
    }

    private static int parseExpires(String raw) {
        if (raw == null || raw.trim().isEmpty()) return -1;
        try {
            int n = Integer.parseInt(raw.trim());
            return n >= 0 ? n : -1;
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static String localName(Element e) {
        String local = e.getLocalName();
        if (local != null && !local.isEmpty()) return local;
        String tag = e.getTagName();
        int colon = tag.indexOf(':');
        return colon >= 0 ? tag.substring(colon + 1) : tag;
    }

    private static Document parseSafeXml(byte[] body) throws Exception {
        String text = new String(body, StandardCharsets.UTF_8);
        String upper = text.toUpperCase(Locale.ROOT);
        if (upper.contains("<!DOCTYPE") || upper.contains("<!ENTITY")) {
            throw new IOException("DTD/ENTITY forbidden in reginfo+xml");
        }
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setNamespaceAware(true);
        factory.setExpandEntityReferences(false);
        try { factory.setXIncludeAware(false); } catch (UnsupportedOperationException ignored) {}
        DocumentBuilder builder = factory.newDocumentBuilder();
        return builder.parse(new ByteArrayInputStream(body));
    }

    private RegEventParser() {}
}
