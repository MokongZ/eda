package com.eda.platform;

import com.eda.delivery.protocol.PlatformWireV2.*;
import com.eda.platform.PlatformPlanningV2.TargetTransport;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * B2-P2 local-only reference transport, no production endpoint configuration.
 * Numeric IPv4 loopback, exact HTTP framing, no DNS/redirect/proxy/automatic retry.
 * It proves reference Java/SQLite v2 interoperability; not Spring/JDBC integration.
 */
public final class ReferenceHttpTargetV2 implements TargetTransport {
    private static final int MAX_REQUEST=1536*1024,MAX_RESPONSE=64*1024,MAX_HEADERS=16*1024;
    private static final String REQUEST="eda-platform-ref-request-v2",RESPONSE="eda-platform-ref-response-v2";
    private final int port;
    private final String bearer;
    private static final ScheduledExecutorService DEADLINES=Executors.newScheduledThreadPool(1,r->{
        Thread t=new Thread(r,"eda-reference-http-deadline");t.setDaemon(true);return t;
    });
    public ReferenceHttpTargetV2(int port,String bearer){
        check(port>=1&&port<=65535,"invalid reference port");
        check(bearer!=null&&bearer.matches("[A-Za-z0-9_-]{16,512}"),"invalid reference credential");
        this.port=port;this.bearer=bearer;
    }
    private static void check(boolean ok,String why){if(!ok)throw new IllegalArgumentException(why);}
    private static void string(DataOutputStream out,String value)throws IOException{
        if(value==null){out.writeInt(-1);return;}
        var buffer=StandardCharsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).encode(java.nio.CharBuffer.wrap(value));
        int n=buffer.remaining();check(n<=MAX_REQUEST,"reference field cap");
        byte[] b=new byte[n];buffer.get(b);out.writeInt(n);out.write(b);
    }
    private static void bytes(DataOutputStream out,byte[] value)throws IOException{
        if(value==null){out.writeInt(-1);return;}check(value.length<=MAX_REQUEST,"reference binary cap");
        out.writeInt(value.length);out.write(value);
    }
    private static String string(DataInputStream in,boolean nullable)throws IOException{
        int n=in.readInt();
        if(n==-1&&nullable)return null;
        check(n>=0&&n<=MAX_RESPONSE&&n<=in.available(),"invalid response field length");
        byte[] raw=in.readNBytes(n);check(raw.length==n,"truncated response field");
        try{return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(raw)).toString();}
        catch(CharacterCodingException invalid){throw new IllegalArgumentException("noncanonical response text",invalid);}
    }
    private static long number(String value){
        check(value!=null&&value.matches("0|[1-9][0-9]{0,18}"),"noncanonical number");
        return Long.parseLong(value);
    }
    private static void numbers(DataOutputStream out,long... values)throws IOException{
        for(long v:values){check(v>=0,"negative number");string(out,Long.toString(v));}
    }
    private static void claim(DataOutputStream out,Claim c)throws IOException{
        Manifest m=c.manifest();Plan p=m.plan();Route r=p.route();
        for(String v:new String[]{r.sourceId(),r.scopeKey(),r.accessMode().name(),r.targetId(),r.physicalTargetId(),r.partition(),
                p.sourceRegistrationVersion(),p.targetRegistrationVersion(),p.mappingVersion(),p.sourceRevision(),p.sourceSnapshotDigest()})
            string(out,v);
        numbers(out,p.priorSuccessSequence());string(out,p.priorProjectionDigest());string(out,p.nextProjectionDigest());
        numbers(out,m.sequence());string(out,m.batchId());numbers(out,c.epoch(),m.batches().size());
        for(String d:m.orderedBatchDigests())string(out,d);
        string(out,r.laneId());string(out,p.digest());string(out,m.digest());
    }
    private static void batch(DataOutputStream out,Batch b)throws IOException{
        numbers(out,b.ordinal(),b.events().size());
        for(Event event:b.events()){
            Key k=event.key();
            for(String v:new String[]{k.subject().name(),k.container(),k.resourceType(),k.id(),k.direction(),k.relationType(),
                    k.targetContainer(),k.targetResourceType(),k.targetId(),k.relationId(),event.operation().name(),event.beforeDigest()})
                string(out,v);
            bytes(out,event.after()==null?null:event.after().bytes());
            string(out,event.id());string(out,event.digest());
        }
        string(out,b.digest());
    }
    private byte[] request(String operation,Claim c,Batch b){
        try{
            var body=new ByteArrayOutputStream();
            try(var out=new DataOutputStream(body)){
                string(out,REQUEST);string(out,operation);claim(out,c);
                if(b!=null)batch(out,b);
            }
            byte[] payload=body.toByteArray();check(payload.length<=MAX_REQUEST,"encoded request cap");
            return exchange(operation,payload);
        }catch(IOException e){throw new IllegalStateException("reference HTTP outcome unknown; reconcile exact claim",e);}
    }
    private static String asciiLine(InputStream in,int[] total)throws IOException{
        var line=new ByteArrayOutputStream();
        while(true){
            int c=in.read();check(c!=-1,"truncated reference HTTP headers");
            check(++total[0]<=MAX_HEADERS&&line.size()<4096,"header cap");
            if(c=='\r'){
                check(in.read()=='\n',"invalid HTTP line ending");total[0]++;return line.toString(StandardCharsets.US_ASCII);
            }
            check(c>=0x20&&c<0x7f,"invalid HTTP header byte");line.write(c);
        }
    }
    private byte[] exchange(String operation,byte[] body)throws IOException{
        check(operation.matches("claim|apply|finish|abort|terminal"),"unknown operation");
        return exchangeRaw("POST","/reference/v2/"+operation,body,MAX_RESPONSE);
    }
    /** Fixed local reference source endpoint only; no external URL or DNS. */
    static byte[] sourceSnapshot(int port,String bearer,int maxResponse){
        check(maxResponse>0&&maxResponse<=PlatformStoredCodec.MAX_PROJECTION_BYTES+16384,"source response cap");
        try{return new ReferenceHttpTargetV2(port,bearer).exchangeRaw("GET","/reference/v2/source",new byte[0],maxResponse);}
        catch(IOException e){throw new IllegalStateException("reference source read incomplete",e);}
    }
    private byte[] exchangeRaw(String method,String path,byte[] body,int maxResponse)throws IOException{
        try(Socket socket=new Socket()){
            var cancel=DEADLINES.schedule(()->{try{socket.close();}catch(IOException ignored){}},8,TimeUnit.SECONDS);
            try{
                socket.connect(new InetSocketAddress(InetAddress.getByAddress(new byte[]{127,0,0,1}),port),3000);
                socket.setSoTimeout(5000);
                var out=socket.getOutputStream();
                String headers=method+" "+path+" HTTP/1.0\r\nHost: 127.0.0.1:"+port+
                        "\r\nAuthorization: Bearer "+bearer+"\r\nContent-Type: application/octet-stream\r\n"+
                        "Content-Length: "+body.length+"\r\nConnection: close\r\n\r\n";
                out.write(headers.getBytes(StandardCharsets.US_ASCII));out.write(body);out.flush();socket.shutdownOutput();
                var in=new java.io.BufferedInputStream(socket.getInputStream());
                int[] used={0};
                String status=asciiLine(in,used);
                check(status.matches("HTTP/1\\.0 200(?: [ -~]*)?"),"receiver did not confirm request; reconcile exact claim");
                Map<String,String> hs=new HashMap<>();
                for(String line=asciiLine(in,used);!line.isEmpty();line=asciiLine(in,used)){
                    int split=line.indexOf(':');check(split>0,"malformed receiver header");
                    String name=line.substring(0,split).toLowerCase(java.util.Locale.ROOT),value=line.substring(split+1).strip();
                    check(name.matches("[a-z0-9-]+")&&hs.putIfAbsent(name,value)==null,"duplicate or invalid receiver header");
                }
                check("application/octet-stream".equals(hs.get("content-type"))&&!hs.containsKey("transfer-encoding")
                        &&!hs.containsKey("content-encoding"),"unsupported receiver response framing");
                long length=number(hs.get("content-length"));check(length<=maxResponse,"response cap");
                byte[] raw=in.readNBytes((int)length);check(raw.length==length,"incomplete receiver response");
                check(in.read()==-1,"trailing HTTP response bytes");
                return raw;
            }finally{cancel.cancel(false);}
        }
    }
    private DataInputStream response(String op,Claim c,Batch b)throws IOException{
        var in=new DataInputStream(new ByteArrayInputStream(request(op,c,b)));
        check(RESPONSE.equals(string(in,false))&&op.equals(string(in,false)),"wrong response operation");
        return in;
    }
    private static void eof(DataInputStream in)throws IOException{check(in.available()==0,"unexpected trailing response bytes");}
    @Override public void claim(Claim c){
        try(var in=response("claim",c,null)){
            check("CLAIM".equals(string(in,false))&&c.manifest().digest().equals(string(in,false))&&number(string(in,false))==c.epoch(),
                    "claim acknowledgement mismatch; reconcile exact claim");eof(in);
        }catch(IOException e){throw new IllegalStateException("invalid reference claim response; reconcile exact claim",e);}
    }
    @Override public String apply(Claim c,Batch b){
        check(b.ordinal()<c.manifest().batches().size()&&c.manifest().batches().get(b.ordinal()).equals(b),"batch not committed");
        try(var in=response("apply",c,b)){
            check("BATCH".equals(string(in,false))&&number(string(in,false))==b.ordinal(),"batch ordinal mismatch");
            String digest=string(in,false);check(b.digest().equals(digest),"batch acknowledgement mismatch");
            eof(in);return digest;
        }catch(IOException e){throw new IllegalStateException("invalid reference batch response; reconcile exact claim",e);}
    }
    private Optional<TerminalEvidence> terminalResponse(String operation,Claim c,TerminalKind required){
        try(var in=response(operation,c,null)){
            String tag=string(in,false);
            if("ABSENT".equals(tag)){
                check(required==null,"missing terminal evidence");eof(in);return Optional.empty();
            }
            check("TERMINAL".equals(tag),"invalid terminal response");
            TerminalEvidence t=new TerminalEvidence(string(in,false),string(in,false),number(string(in,false)),
                    string(in,false),number(string(in,false)),string(in,false),TerminalKind.valueOf(string(in,false)),
                    number(string(in,false)),string(in,true),string(in,false));
            eof(in);
            if(required==null)t.verifyExact(c);else {check(t.receiverEpoch()==c.epoch(),"active terminal epoch mismatch; reconcile via exact lookup");t.verifyExact(c,required);}
            return Optional.of(t);
        }catch(IOException e){throw new IllegalStateException("invalid terminal response; reconcile exact claim",e);}
    }
    @Override public Optional<TerminalEvidence> terminal(Claim c){return terminalResponse("terminal",c,null);}
    @Override public TerminalEvidence finish(Claim c){return terminalResponse("finish",c,TerminalKind.FINISHED).orElseThrow();}
    @Override public TerminalEvidence abort(Claim c){return terminalResponse("abort",c,TerminalKind.ABORTED).orElseThrow();}
}
