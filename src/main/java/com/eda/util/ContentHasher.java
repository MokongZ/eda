package com.eda.util;

import com.eda.domain.model.ExternalRelation;
import com.eda.domain.model.ExternalResource;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

import java.util.Map;
import java.util.TreeMap;

/** Versioned, length-enclosed content identities. Relation content is diffed independently. */
public final class ContentHasher {
    private ContentHasher() {}

    public static String hash(ExternalResource r) {
        Digester d=new Digester("eda-resource-content-v2");
        d.add(r.resourceType());
        d.add(r.title());
        d.add(r.content());
        d.add(r.parentExternalId());
        d.add(Boolean.toString(r.deleted()));
        attributes(d,r.attributes());
        return d.finish();
    }

    /** Relation key includes stable external link ID where supplied plus directed endpoint identity. */
    public static String relationIdentity(ExternalRelation r) {
        if (r==null || blank(r.direction()) || blank(r.relationType())
                || blank(r.targetContainerKey()) || blank(r.targetExternalId())) {
            throw new IllegalArgumentException("relation identity fields must be nonblank");
        }
        Digester d=new Digester("eda-relation-identity-v2");
        d.add(r.relationId());
        d.add(r.direction());
        d.add(r.relationType());
        d.add(r.targetContainerKey());
        d.add(r.targetResourceType());
        d.add(r.targetExternalId());
        return d.finish();
    }

    public static String relationHash(ExternalRelation r) {
        Digester d=new Digester("eda-relation-content-v2");
        d.add(relationIdentity(r));
        d.add(r.targetVersion());
        d.add(r.targetVisibility());
        attributes(d,r.attributes());
        return d.finish();
    }

    private static void attributes(Digester d,Map<String,String> attrs) {
        if(attrs==null){d.add(null);return;}
        if(attrs.keySet().stream().anyMatch(java.util.Objects::isNull))throw new IllegalArgumentException("null attribute key");
        var sorted=new TreeMap<>(attrs);
        d.add(Integer.toString(sorted.size()));
        for(var entry:sorted.entrySet()){
            d.add(entry.getKey());d.add("STRING");d.add(entry.getValue());
        }
    }
    public static void requireUnicodeScalar(String value) {
        if(value!=null && value.codePoints().anyMatch(cp->cp>=0xD800 && cp<=0xDFFF))
            throw new IllegalArgumentException("unpaired Unicode surrogate");
    }
    private static boolean blank(String s){return s==null||s.isBlank();}
    private static final class Digester {
        private final MessageDigest digest;
        Digester(String domain) {
            try { digest=MessageDigest.getInstance("SHA-256"); }
            catch(NoSuchAlgorithmException e){throw new IllegalStateException(e);}
            add(domain);
        }
        void add(String value) {
            if(value==null){ digest.update(ByteBuffer.allocate(4).putInt(-1).array()); return; }
            requireUnicodeScalar(value);
            try {
                ByteBuffer bytes=StandardCharsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT).encode(CharBuffer.wrap(value));
                digest.update(ByteBuffer.allocate(4).putInt(bytes.remaining()).array());digest.update(bytes);
            } catch(CharacterCodingException invalid){throw new IllegalArgumentException("invalid Unicode scalar",invalid);}
        }
        String finish(){return HexFormat.of().formatHex(digest.digest());}
    }
}
