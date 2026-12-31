package com.eda.platform;

import com.eda.platform.PlatformPlanningV2.*;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;
import java.util.function.IntSupplier;
import java.util.function.Supplier;

/** Two bounded synthetic full reference source access paths, NOT native DELTA / authority. */
public final class ReferenceObservationV2 {
    public static final int MAX_FRAME=PlatformStoredCodec.MAX_PROJECTION_BYTES+16384;
    private ReferenceObservationV2(){}
    private static void check(boolean b,String why){if(!b)throw new IllegalArgumentException(why);}
    private static String sha(byte[] raw){
        try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw));}
        catch(NoSuchAlgorithmException e){throw new IllegalStateException(e);}
    }
    private static byte[] bytes(DataInputStream in,int cap)throws IOException{
        int n=in.readInt();check(n>=0&&n<=cap&&n<=in.available(),"source frame length");
        byte[] raw=in.readNBytes(n);check(raw.length==n,"truncated source frame");return raw;
    }
    private static String text(DataInputStream in,int cap)throws IOException{
        return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes(in,cap))).toString();
    }
    public static FullReferenceObservation decode(byte[] supplied,String source,String scope,String version){
        check(supplied!=null&&supplied.length<=MAX_FRAME,"source frame cap");
        byte[] raw=supplied.clone();
        try(var outer=new DataInputStream(new ByteArrayInputStream(raw))){
            check("eda-reference-source-frame-v2".equals(text(outer,128)),"source frame version");
            byte[] body=bytes(outer,MAX_FRAME);
            check(text(outer,64).equals(sha(body))&&outer.available()==0,"source frame integrity");
            try(var in=new DataInputStream(new ByteArrayInputStream(body))){
                check("eda-reference-source-body-v2".equals(text(in,128)),"source body version");
                String sid=text(in,128),actualScope=text(in,512),revVersion=text(in,128);
                check(source.equals(sid)&&scope.equals(actualScope)&&version.equals(revVersion),"source registration/scope mismatch");
                long ordinal=in.readLong();String revision=text(in,96);
                Projection p=PlatformStoredCodec.decodeProjection(bytes(in,PlatformStoredCodec.MAX_PROJECTION_BYTES));
                check(p.digest().equals(text(in,64))&&in.available()==0,"source projection digest/trailing bytes");
                return new FullReferenceObservation(sid,actualScope,revVersion,ordinal,revision,p);
            }
        }catch(IOException e){throw new IllegalArgumentException("invalid or incomplete reference source frame",e);}
    }

    /** Trusted server config selects a fixed filename under private configured root.
     * Publisher MUST never replace or modify a published file. Path attributes are best-effort race detection,
     * not descriptor-level file identity/TOCTOU proof against a writer with directory access. */
    public static final class FileSource implements ReferenceSource {
        private final Path root;
        private final Supplier<String> configuredName;
        private final String source,scope,version;
        public FileSource(Path privateDirectory,Supplier<String> configuredName,String source,String scope,String version){
            Objects.requireNonNull(privateDirectory);
            try{
                check(Files.isDirectory(privateDirectory,LinkOption.NOFOLLOW_LINKS),"private reference source directory required");
                root=privateDirectory.toRealPath();
                var permissions=Files.getPosixFilePermissions(root,LinkOption.NOFOLLOW_LINKS);
                check(permissions.stream().noneMatch(p->p.name().startsWith("GROUP_")||p.name().startsWith("OTHERS_")),"reference source directory not private");
            }catch(IOException e){throw new IllegalArgumentException("reference source directory unavailable",e);}
            this.configuredName=Objects.requireNonNull(configuredName);
            this.source=Objects.requireNonNull(source);this.scope=Objects.requireNonNull(scope);this.version=Objects.requireNonNull(version);
        }
        @Override public FullReferenceObservation readComplete(String requestedScope){
            check(scope.equals(requestedScope),"unregistered source scope");
            String name=configuredName.get();check(name!=null&&name.matches("[A-Za-z0-9_-]{1,80}\\.bin"),"invalid registered source file");
            Path path=root.resolve(name);
            try{
                BasicFileAttributes before=Files.readAttributes(path,BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS);
                check(before.isRegularFile()&&before.fileKey()!=null&&before.size()>0&&before.size()<=MAX_FRAME,"unsafe reference export");
                byte[] raw;
                try(InputStream in=Files.newInputStream(path,LinkOption.NOFOLLOW_LINKS)){raw=in.readNBytes((int)before.size()+1);}
                BasicFileAttributes after=Files.readAttributes(path,BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS);
                check(after.isRegularFile()&&Objects.equals(before.fileKey(),after.fileKey())&&before.size()==after.size()
                        &&raw.length==before.size()&&before.lastModifiedTime().equals(after.lastModifiedTime()),"reference source changed during read");
                return decode(raw,source,scope,version);
            }catch(IOException e){throw new IllegalArgumentException("reference export unavailable or incomplete",e);}
        }
    }

    /** Fixed authenticated numeric-loopback HTTP GET source, selected by server-owned fixture config. */
    public static final class HttpSource implements ReferenceSource {
        private final IntSupplier configuredPort;
        private final String token,source,scope,version;
        public HttpSource(IntSupplier configuredPort,String token,String source,String scope,String version){
            this.configuredPort=Objects.requireNonNull(configuredPort);check(token!=null&&token.matches("[A-Za-z0-9_-]{16,512}"),"invalid source token");
            this.token=token;this.source=Objects.requireNonNull(source);this.scope=Objects.requireNonNull(scope);this.version=Objects.requireNonNull(version);
        }
        @Override public FullReferenceObservation readComplete(String requestedScope){
            check(scope.equals(requestedScope),"unregistered source scope");
            return decode(ReferenceHttpTargetV2.sourceSnapshot(configuredPort.getAsInt(),token,MAX_FRAME),source,scope,version);
        }
    }
}
