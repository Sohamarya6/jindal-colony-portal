package com.jindal.portal.sso;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.fail;

import java.io.ByteArrayInputStream;
import java.io.StringWriter;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.util.Base64;
import java.util.Collections;
import java.util.UUID;
import javax.xml.crypto.dsig.CanonicalizationMethod;
import javax.xml.crypto.dsig.DigestMethod;
import javax.xml.crypto.dsig.Reference;
import javax.xml.crypto.dsig.SignatureMethod;
import javax.xml.crypto.dsig.SignedInfo;
import javax.xml.crypto.dsig.Transform;
import javax.xml.crypto.dsig.XMLSignatureFactory;
import javax.xml.crypto.dsig.dom.DOMSignContext;
import javax.xml.crypto.dsig.spec.C14NMethodParameterSpec;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.transform.TransformerFactory;
import javax.xml.transform.dom.DOMSource;
import javax.xml.transform.stream.StreamResult;
import org.junit.BeforeClass;
import org.junit.Test;
import org.w3c.dom.Document;
import org.w3c.dom.Element;

public class SamlValidatorTest {
    private static PrivateKey key;
    private static X509Certificate cert;
    private static final String ISS = "https://idp.test/entity", AUD = "https://portal.test/app", ACS = "https://portal.test/app/auth/validateSAML.jisl";

    @BeforeClass
    public static void load() throws Exception {
        KeyStore ks = KeyStore.getInstance("PKCS12");
        ks.load(SamlValidatorTest.class.getResourceAsStream("/saml-test.p12"), "changeit".toCharArray());
        key = (PrivateKey) ks.getKey("idp", "changeit".toCharArray());
        cert = (X509Certificate) ks.getCertificate("idp");
    }

    private static String response(String user, Instant notOnOrAfter, boolean signAssertion, boolean sign) throws Exception {
        String id = "_a" + UUID.randomUUID(), rid = "_r" + UUID.randomUUID();
        String xml = "<samlp:Response xmlns:samlp=\"urn:oasis:names:tc:SAML:2.0:protocol\" xmlns:saml=\"urn:oasis:names:tc:SAML:2.0:assertion\" ID=\"" + rid + "\" Version=\"2.0\">"
                + "<samlp:Status><samlp:StatusCode Value=\"urn:oasis:names:tc:SAML:2.0:status:Success\"/></samlp:Status>"
                + "<saml:Assertion ID=\"" + id + "\" Version=\"2.0\"><saml:Issuer>" + ISS + "</saml:Issuer>"
                + "<saml:Subject><saml:NameID>" + user + "</saml:NameID><saml:SubjectConfirmation><saml:SubjectConfirmationData Recipient=\"" + ACS + "\"/></saml:SubjectConfirmation></saml:Subject>"
                + "<saml:Conditions NotBefore=\"" + Instant.now().minusSeconds(60) + "\" NotOnOrAfter=\"" + notOnOrAfter + "\"><saml:AudienceRestriction><saml:Audience>" + AUD + "</saml:Audience></saml:AudienceRestriction></saml:Conditions>"
                + "</saml:Assertion></samlp:Response>";
        DocumentBuilderFactory f = DocumentBuilderFactory.newInstance(); f.setNamespaceAware(true);
        Document d = f.newDocumentBuilder().parse(new ByteArrayInputStream(xml.getBytes("UTF-8")));
        if (sign) {
            Element target = signAssertion ? (Element) d.getElementsByTagNameNS("urn:oasis:names:tc:SAML:2.0:assertion", "Assertion").item(0) : d.getDocumentElement();
            target.setIdAttribute("ID", true);
            XMLSignatureFactory fac = XMLSignatureFactory.getInstance("DOM");
            Reference ref = fac.newReference("#" + target.getAttribute("ID"), fac.newDigestMethod(DigestMethod.SHA256, null),
                    java.util.Arrays.asList(fac.newTransform(Transform.ENVELOPED, (javax.xml.crypto.dsig.spec.TransformParameterSpec) null), fac.newTransform("http://www.w3.org/2001/10/xml-exc-c14n#", (javax.xml.crypto.dsig.spec.TransformParameterSpec) null)), null, null);
            SignedInfo si = fac.newSignedInfo(fac.newCanonicalizationMethod(CanonicalizationMethod.EXCLUSIVE, (C14NMethodParameterSpec) null), fac.newSignatureMethod(SignatureMethod.RSA_SHA256, null), Collections.singletonList(ref));
            // the signature goes right after the Issuer (assertion) or first child (response)
            org.w3c.dom.Node before = signAssertion ? target.getElementsByTagNameNS("urn:oasis:names:tc:SAML:2.0:assertion", "Subject").item(0) : target.getFirstChild();
            fac.newXMLSignature(si, null).sign(new DOMSignContext(key, target, before));
        }
        StringWriter w = new StringWriter();
        TransformerFactory.newInstance().newTransformer().transform(new DOMSource(d), new StreamResult(w));
        return Base64.getEncoder().encodeToString(w.toString().getBytes("UTF-8"));
    }

    private static SamlValidator v() { return new SamlValidator(cert, ISS, AUD, ACS); }

    private static void rejected(String why, String b64) {
        try { v().nameId(b64, Instant.now()); fail("accepted: " + why); } catch (SamlValidator.SamlException expected) { /* good */ }
    }

    @Test public void acceptsSignedAssertion() throws Exception { assertEquals("a@b.com", v().nameId(response("a@b.com", Instant.now().plusSeconds(300), true, true), Instant.now())); }
    @Test public void acceptsSignedResponse() throws Exception { assertEquals("c@d.com", v().nameId(response("c@d.com", Instant.now().plusSeconds(300), false, true), Instant.now())); }
    @Test public void rejectsUnsigned() throws Exception { rejected("unsigned", response("x@y.com", Instant.now().plusSeconds(300), true, false)); }
    @Test public void rejectsExpired() throws Exception { rejected("expired", response("x@y.com", Instant.now().minusSeconds(600), true, true)); }
    @Test public void rejectsTamperedName() throws Exception {
        String ok = new String(Base64.getDecoder().decode(response("victim@y.com", Instant.now().plusSeconds(300), true, true)), "UTF-8");
        rejected("tampered", Base64.getEncoder().encodeToString(ok.replace("victim@y.com", "admin@y.com").getBytes("UTF-8")));
    }
    @Test public void rejectsReplay() throws Exception {
        String r = response("once@y.com", Instant.now().plusSeconds(300), true, true);
        v().nameId(r, Instant.now());
        rejected("replay", r);
    }
    @Test public void rejectsWrongAudience() throws Exception {
        try { new SamlValidator(cert, ISS, "https://other", ACS).nameId(response("a@b.com", Instant.now().plusSeconds(300), true, true), Instant.now()); fail("wrong audience accepted"); } catch (SamlValidator.SamlException expected) { /* good */ }
    }
    @Test public void rejectsOtherIssuersKey() throws Exception {
        java.security.KeyPairGenerator g = java.security.KeyPairGenerator.getInstance("RSA"); g.initialize(2048);
        java.security.PublicKey other = g.generateKeyPair().getPublic();
        X509Certificate fake = new X509Certificate() { // only getPublicKey is used by the validator
            @Override public java.security.PublicKey getPublicKey() { return other; }
            @Override public void checkValidity() { } @Override public void checkValidity(java.util.Date d) { } @Override public int getVersion() { return 3; }
            @Override public java.math.BigInteger getSerialNumber() { return null; } @Override public java.security.Principal getIssuerDN() { return null; }
            @Override public java.security.Principal getSubjectDN() { return null; } @Override public java.util.Date getNotBefore() { return null; } @Override public java.util.Date getNotAfter() { return null; }
            @Override public byte[] getTBSCertificate() { return null; } @Override public byte[] getSignature() { return null; } @Override public String getSigAlgName() { return null; }
            @Override public String getSigAlgOID() { return null; } @Override public byte[] getSigAlgParams() { return null; } @Override public boolean[] getIssuerUniqueID() { return null; }
            @Override public boolean[] getSubjectUniqueID() { return null; } @Override public boolean[] getKeyUsage() { return null; } @Override public int getBasicConstraints() { return -1; }
            @Override public byte[] getEncoded() { return null; } @Override public void verify(java.security.PublicKey k) { } @Override public void verify(java.security.PublicKey k, String s) { }
            @Override public String toString() { return "fake"; } @Override public boolean hasUnsupportedCriticalExtension() { return false; }
            @Override public java.util.Set<String> getCriticalExtensionOIDs() { return null; } @Override public java.util.Set<String> getNonCriticalExtensionOIDs() { return null; }
            @Override public byte[] getExtensionValue(String oid) { return null; }
        };
        try { new SamlValidator(fake, ISS, AUD, ACS).nameId(response("a@b.com", Instant.now().plusSeconds(300), true, true), Instant.now()); fail("signature of another key accepted"); } catch (SamlValidator.SamlException expected) { /* good */ }
    }
}
