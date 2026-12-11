package com.jindal.portal.sso;

import java.io.ByteArrayInputStream;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import javax.xml.XMLConstants;
import javax.xml.crypto.dsig.Reference;
import javax.xml.crypto.dsig.XMLSignature;
import javax.xml.crypto.dsig.XMLSignatureFactory;
import javax.xml.crypto.dsig.dom.DOMValidateContext;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

/**
 * Validates a SAML 2.0 Response posted to the portal (HTTP-POST binding) and returns the NameID of the signed assertion.
 *
 * <p>This is the part the original portal skipped: it read the NameID from whatever was posted, so anybody could sign in as
 * anybody. Here the XML signature must verify against the identity provider's certificate, the signed element must be the one
 * the NameID is read from (no signature-wrapping), the status must be Success, the time window, issuer and audience must match
 * and an assertion id can be used once.
 */
public final class SamlValidator {
    private static final String NS_P = "urn:oasis:names:tc:SAML:2.0:protocol";
    private static final String NS_A = "urn:oasis:names:tc:SAML:2.0:assertion";
    private static final long SKEW_SECONDS = 120;
    private static final Map<String, Long> SEEN = new ConcurrentHashMap<>();

    private final X509Certificate idpCert;
    private final String issuer, audience, acsUrl;

    /** issuer, audience and acsUrl are optional (null = not checked); set all three in production. */
    public SamlValidator(X509Certificate idpCert, String issuer, String audience, String acsUrl) {
        this.idpCert = idpCert; this.issuer = blank(issuer); this.audience = blank(audience); this.acsUrl = blank(acsUrl);
    }

    private static String blank(String s) { return s == null || s.isBlank() ? null : s.trim(); }

    public static final class SamlException extends Exception {
        private static final long serialVersionUID = 1L;
        public SamlException(String m) { super(m); }
    }

    public String nameId(String samlResponseBase64, Instant now) throws SamlException {
        Document doc;
        try {
            byte[] xml = Base64.getMimeDecoder().decode(samlResponseBase64);
            DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
            f.setNamespaceAware(true);
            f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            f.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            f.setXIncludeAware(false); f.setExpandEntityReferences(false);
            doc = f.newDocumentBuilder().parse(new ByteArrayInputStream(xml));
        } catch (Exception e) { throw new SamlException("The SAML response could not be read."); }

        Element response = doc.getDocumentElement();
        if (!NS_P.equals(response.getNamespaceURI()) || !"Response".equals(response.getLocalName())) throw new SamlException("Not a SAML response.");
        markIds(response);

        // 1. every signature must verify against the IdP certificate; remember which elements it protects
        Set<Element> signed = new HashSet<>();
        NodeList sigs = doc.getElementsByTagNameNS(XMLSignature.XMLNS, "Signature");
        if (sigs.getLength() == 0) throw new SamlException("The SAML response is not signed.");
        XMLSignatureFactory fac = XMLSignatureFactory.getInstance("DOM");
        for (int i = 0; i < sigs.getLength(); i++) {
            Element sig = (Element) sigs.item(i);
            Element parent = (Element) sig.getParentNode();
            try {
                DOMValidateContext ctx = new DOMValidateContext(idpCert.getPublicKey(), sig);
                ctx.setProperty("org.jcp.xml.dsig.secureValidation", Boolean.TRUE);
                XMLSignature xs = fac.unmarshalXMLSignature(ctx);
                if (!xs.validate(ctx)) throw new SamlException("The SAML signature is not valid.");
                for (Object o : xs.getSignedInfo().getReferences()) {
                    String uri = ((Reference) o).getURI();
                    if (uri == null || !uri.startsWith("#") || !uri.substring(1).equals(parent.getAttribute("ID"))) throw new SamlException("The SAML signature does not cover its own element.");
                }
            } catch (SamlException e) { throw e; } catch (Exception e) { throw new SamlException("The SAML signature could not be verified."); }
            signed.add(parent);
        }

        // 2. status
        Element status = one(response, NS_P, "Status");
        Element code = status == null ? null : one(status, NS_P, "StatusCode");
        if (code == null || !"urn:oasis:names:tc:SAML:2.0:status:Success".equals(code.getAttribute("Value"))) throw new SamlException("The identity provider did not confirm the sign-in.");

        // 3. exactly one assertion, a direct child of the response, protected by a verified signature
        List<Element> assertions = children(response, NS_A, "Assertion");
        if (assertions.size() != 1 || doc.getElementsByTagNameNS(NS_A, "Assertion").getLength() != 1) throw new SamlException("Expected exactly one assertion.");
        Element a = assertions.get(0);
        if (!signed.contains(a) && !signed.contains(response)) throw new SamlException("The assertion is not covered by the signature.");

        // 4. issuer, time window, audience, recipient
        Element iss = one(a, NS_A, "Issuer");
        if (issuer != null && (iss == null || !issuer.equals(iss.getTextContent().trim()))) throw new SamlException("Unexpected SAML issuer.");
        Element cond = one(a, NS_A, "Conditions");
        if (cond == null) throw new SamlException("The assertion has no validity window.");
        Instant nb = time(cond.getAttribute("NotBefore")), na = time(cond.getAttribute("NotOnOrAfter"));
        if (na == null) throw new SamlException("The assertion has no expiry.");
        if (nb != null && now.plusSeconds(SKEW_SECONDS).isBefore(nb)) throw new SamlException("The assertion is not valid yet.");
        if (!now.minusSeconds(SKEW_SECONDS).isBefore(na)) throw new SamlException("The assertion has expired.");
        if (audience != null) {
            boolean ok = false;
            NodeList auds = cond.getElementsByTagNameNS(NS_A, "Audience");
            for (int i = 0; i < auds.getLength(); i++) if (audience.equals(auds.item(i).getTextContent().trim())) ok = true;
            if (!ok) throw new SamlException("The assertion is for a different service.");
        }
        Element subject = one(a, NS_A, "Subject");
        Element nid = subject == null ? null : one(subject, NS_A, "NameID");
        if (nid == null || nid.getTextContent().trim().isEmpty()) throw new SamlException("The assertion has no user name.");
        if (acsUrl != null && subject != null) {
            NodeList scd = subject.getElementsByTagNameNS(NS_A, "SubjectConfirmationData");
            for (int i = 0; i < scd.getLength(); i++) {
                String rcp = ((Element) scd.item(i)).getAttribute("Recipient");
                if (!rcp.isEmpty() && !rcp.equals(acsUrl)) throw new SamlException("The assertion was issued for a different address.");
            }
        }

        // 5. one use only
        String id = a.getAttribute("ID");
        if (id.isEmpty()) throw new SamlException("The assertion has no id.");
        long cutoff = now.minusSeconds(3600).toEpochMilli();
        SEEN.values().removeIf(t -> t < cutoff);
        if (SEEN.putIfAbsent(id, now.toEpochMilli()) != null) throw new SamlException("This sign-in response was already used.");
        return nid.getTextContent().trim();
    }

    private static Instant time(String s) {
        if (s == null || s.isEmpty()) return null;
        try { return Instant.parse(s); } catch (RuntimeException e) { throw new IllegalArgumentException("Bad SAML time " + s); }
    }

    private static void markIds(Element root) {
        List<Element> all = new ArrayList<>();
        all.add(root);
        NodeList n = root.getElementsByTagNameNS(NS_A, "Assertion");
        for (int i = 0; i < n.getLength(); i++) all.add((Element) n.item(i));
        for (Element e : all) if (e.hasAttribute("ID")) e.setIdAttribute("ID", true);
    }

    private static Element one(Element parent, String ns, String name) {
        NodeList l = parent.getElementsByTagNameNS(ns, name);
        return l.getLength() == 0 ? null : (Element) l.item(0);
    }

    private static List<Element> children(Element parent, String ns, String name) {
        List<Element> out = new ArrayList<>();
        for (Node n = parent.getFirstChild(); n != null; n = n.getNextSibling())
            if (n instanceof Element && ns.equals(n.getNamespaceURI()) && name.equals(n.getLocalName())) out.add((Element) n);
        return out;
    }
}
