package com.eda.domain.model;

import com.eda.delivery.protocol.ReceiverProtocol.Digester;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Typed canonical values for a future authoritative source contract. No coercion of unknown type. */
public final class CanonicalTypedValue {
    public enum Type { MISSING,NULL,STRING,BOOLEAN,INTEGER,DECIMAL,DATE,DATETIME,ENUM,REF,ARRAY,SET,OBJECT }
    private final Type type;
    private final Object value;
    private final String canonicalDigest;
    private final int depth,nodes,bytes;
    private static final int MAX_DEPTH=64,MAX_NODES=32768,MAX_BYTES=256*1024,MAX_DIGITS=10000;

    public CanonicalTypedValue(Type type,Object supplied) {
        if(type==null)throw new IllegalArgumentException("value type required");
        this.type=type;
        this.value=normalize(type,supplied);
        long n=1,b=type.name().length()+8;int d=1;
        if(type==Type.ARRAY||type==Type.SET){
            for(Object o:(List<?>)this.value){
                var child=(CanonicalTypedValue)o;n+=child.nodes;b+=child.bytes;d=Math.max(d,1+child.depth);
                requireBounds(n,b,d);
            }
        }else if(type==Type.OBJECT){
            for(var entry:((Map<?,?>)this.value).entrySet()){
                var child=(CanonicalTypedValue)entry.getValue();n+=child.nodes;b+=utf8Length((String)entry.getKey())+child.bytes;d=Math.max(d,1+child.depth);
                requireBounds(n,b,d);
            }
        }else if(this.value!=null)b+=utf8Length(this.value.toString());
        requireBounds(n,b,d);
        this.nodes=(int)n;this.bytes=(int)b;this.depth=d;
        this.canonicalDigest=computeDigest();
    }
    public Type type(){return type;}
    public Object value(){return value;}

    private static Object normalize(Type type,Object value) {
        return switch(type){
            case MISSING,NULL->{if(value!=null)throw new IllegalArgumentException("null/missing must not have payload");yield null;}
            case STRING,ENUM,REF->{if(!(value instanceof String text))throw new IllegalArgumentException("string expected");utf8Length(text);yield text;}
            case BOOLEAN->{if(!(value instanceof Boolean flag))throw new IllegalArgumentException("boolean expected");yield flag;}
            case INTEGER->{
                if(value instanceof BigInteger integer){if(integer.bitLength()>MAX_DIGITS*4)throw new IllegalArgumentException("integer too large");yield boundedInteger(integer);}
                if(value instanceof String text){if(text.length()>MAX_DIGITS+1)throw new IllegalArgumentException("integer too large");yield boundedInteger(new BigInteger(text));}
                if(value instanceof Byte||value instanceof Short||value instanceof Integer||value instanceof Long)
                    yield value.toString();
                throw new IllegalArgumentException("exact integer expected");
            }
            case DECIMAL->{
                BigDecimal number;
                if(value instanceof BigDecimal b){if(b.unscaledValue().bitLength()>MAX_DIGITS*4)throw new IllegalArgumentException("decimal too large");number=b;}
                else if(value instanceof String text){if(text.length()>MAX_DIGITS+32)throw new IllegalArgumentException("decimal too large");number=new BigDecimal(text);}
                else throw new IllegalArgumentException("exact decimal string or BigDecimal expected");
                // Caller may retain source precision separately as typed metadata.
                if(Math.abs((long)number.scale())>10000||number.precision()>10000)
                    throw new IllegalArgumentException("decimal magnitude exceeds canonical limit");
                yield number.stripTrailingZeros().toPlainString();
            }
            case DATE->{if(!(value instanceof String text)||text.length()>128)throw new IllegalArgumentException("date string expected");yield LocalDate.parse(text).toString();}
            case DATETIME->{if(!(value instanceof String text)||text.length()>128)throw new IllegalArgumentException("offset date-time expected");
                yield OffsetDateTime.parse(text).toInstant().toString();}
            case ARRAY,SET->{
                if(!(value instanceof List<?> list))throw new IllegalArgumentException("typed array expected");
                if(list.size()>32768)throw new IllegalArgumentException("array too large");
                var normalized=new ArrayList<CanonicalTypedValue>();
                for(Object item:list){
                    if(!(item instanceof CanonicalTypedValue typed))throw new IllegalArgumentException("typed array item expected");
                    normalized.add(typed);
                }
                if(type==Type.SET){
                    var sorted=new TreeMap<String,CanonicalTypedValue>();
                    for(var item:normalized)sorted.putIfAbsent(item.digest(),item);
                    normalized=new ArrayList<>(sorted.values());
                }
                yield List.copyOf(normalized);
            }
            case OBJECT->{
                if(!(value instanceof Map<?,?> map))throw new IllegalArgumentException("typed object expected");
                if(map.size()>32768)throw new IllegalArgumentException("object too large");
                var sorted=new TreeMap<String,CanonicalTypedValue>();
                for(var entry:map.entrySet()){
                    if(!(entry.getKey() instanceof String key)||!(entry.getValue() instanceof CanonicalTypedValue typed))
                        throw new IllegalArgumentException("typed object entry expected");
                    // A missing field and an absent field are semantically the same. Explicit NULL persists.
                    utf8Length(key);
                    if(typed.type()!=Type.MISSING)sorted.put(key,typed);
                }
                yield java.util.Collections.unmodifiableMap(sorted);
            }
        };
    }

    public String digest(){return canonicalDigest;}

    private String computeDigest(){
        var d=new Digester("eda-typed-value-v2");
        d.add(type.name());
        switch(type){
            case MISSING,NULL -> d.add(null);
            case ARRAY,SET -> {
                @SuppressWarnings("unchecked") var list=(List<CanonicalTypedValue>)value;
                d.add(Integer.toString(list.size()));for(var item:list)d.add(item.digest());
            }
            case OBJECT -> {
                @SuppressWarnings("unchecked") var map=(Map<String,CanonicalTypedValue>)value;
                d.add(Integer.toString(map.size()));for(var entry:map.entrySet()){d.add(entry.getKey());d.add(entry.getValue().digest());}
            }
            default -> d.add(value.toString());
        }
        return d.finish();
    }
    private static String boundedInteger(BigInteger n){
        String text=n.toString();
        if(text.length()>MAX_DIGITS+1)throw new IllegalArgumentException("integer too large");
        return text;
    }
    private static void requireBounds(long nodes,long bytes,int depth){
        if(nodes>MAX_NODES||bytes>MAX_BYTES||depth>MAX_DEPTH)throw new IllegalArgumentException("typed value structural budget exceeded");
    }
    private static int utf8Length(String text){
        if(text.length()>MAX_BYTES)throw new IllegalArgumentException("string too large");
        try{
            int n=java.nio.charset.StandardCharsets.UTF_8.newEncoder()
                    .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                    .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                    .encode(java.nio.CharBuffer.wrap(text)).remaining();
            if(n>MAX_BYTES)throw new IllegalArgumentException("string too large");
            return n;
        }catch(java.nio.charset.CharacterCodingException e){throw new IllegalArgumentException("invalid Unicode scalar",e);}
    }
}
