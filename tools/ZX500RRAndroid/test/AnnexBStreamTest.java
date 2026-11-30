package dev.zx500rr.test;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** JVM-only tests for byte-stream framing. First argument is evidence/video/initial_video.h264.
 * Optional second argument holds known complete codec packets (a big-endian length then bytes). */
public final class AnnexBStreamTest {
    private static final class Packets implements AvcPackets.Output {
        final List<byte[]> data = new ArrayList<>();
        final List<Boolean> pictures = new ArrayList<>();
        @Override public void send(byte[] bytes, boolean picture) {
            data.add(bytes);
            pictures.add(picture);
        }
        void matches(Packets other) {
            check(pictures.equals(other.pictures), "config / picture sequence");
            for (int i=0; i<data.size(); i++) check(Arrays.equals(data.get(i), other.data.get(i)), "packet "+i);
        }
    }

    private static void check(boolean value, String msg) {
        if (!value) throw new AssertionError(msg);
    }
    private static byte[] nal(int... body) {
        byte[] b = new byte[4+body.length];
        b[3] = 1;
        for (int i=0; i<body.length; i++) b[4+i] = (byte)body[i];
        return b;
    }
    private static byte[] join(byte[]... parts) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        for (byte[] part : parts) b.write(part);
        return b.toByteArray();
    }
    private static void feed(AnnexBStream parser, byte[] bytes, int chunk) throws Exception {
        for (int p=0; p<bytes.length; p+=chunk) {
            byte[] part = Arrays.copyOfRange(bytes,p,Math.min(bytes.length,p+chunk));
            parser.feed(part,part.length);
        }
    }
    private static void roundTrip(byte[] bytes, Packets expected, int chunk) throws Exception {
        Packets out = new Packets();
        AnnexBStream parser = new AnnexBStream(out);
        feed(parser,bytes,chunk);
        parser.finish();
        parser.finish();
        out.matches(expected);
    }
    private interface Work { void run() throws Exception; }
    private static void fails(Work work) throws Exception {
        try { work.run(); } catch (IOException expected) { return; }
        throw new AssertionError("expected parser to reject invalid bytes");
    }

    public static void main(String[] args) throws Exception {
        byte[] sps = nal(0x67,0x64,0,0x1e), pps = nal(0x68,0xee,0x06,0xf2,0xc0);
        byte[] aud = nal(0x09,0xf0), sei = nal(0x06,5,0x80);
        byte[] idr = nal(0x65,0x88,0,0,3,0,0x80), slice2 = nal(0x65,0x40,0x80);
        byte[] first = nal(0x41,0x90,0xed), last = nal(0x41,0x89,0x80), eos = nal(0x0a,0x80);
        Packets expected = new Packets();
        expected.send(sps,false); expected.send(pps,false);
        expected.send(join(aud,sei,idr,slice2),true); expected.send(first,true); expected.send(join(last,eos),true);
        byte[] wire = join(sps,pps,aud,sei,idr,slice2,first,last,eos);
        for (int i=1; i<=wire.length+1; i++) roundTrip(wire,expected,i);

        // Mixed 3/4-byte start codes, trailing zero_8bits and a prefix split between reads.
        byte[] shorter = Arrays.copyOfRange(first,1,first.length);
        roundTrip(join(sps,pps,aud,sei,idr,slice2,new byte[3],shorter,last,eos,new byte[3]),expected,2);

        // A split inside the final slice of a multi-slice picture must never trigger a flush.
        // Once the next slice BEGINS, the previous picture no longer waits for more bytes.
        Packets immediate = new Packets();
        AnnexBStream streaming = new AnnexBStream(immediate);
        feed(streaming,join(sps,pps,idr,slice2),1);
        check(immediate.pictures.equals(Arrays.asList(false,false)),"no guessed idle/read boundary");
        feed(streaming,Arrays.copyOf(first,5),1);
        check(immediate.data.size()==2,"next slice's NAL header alone is ambiguous");
        feed(streaming,new byte[]{first[5]},1);
        check(Arrays.equals(immediate.data.get(2),join(idr,slice2)),"previous AU emitted at next slice marker");
        feed(streaming,last,2);
        check(immediate.pictures.size()==4,"prior P slice available before EOF");
        streaming.finish();
        check(immediate.pictures.size()==5,"clean EOF flushes last picture");

        fails(()->feed(new AnnexBStream(new Packets()),new byte[]{0,0,5},3));
        fails(()->feed(new AnnexBStream(new Packets()),join(sps,pps,slice2),7));
        fails(()->feed(new AnnexBStream(new Packets()),join(sps,pps,first),3));
        fails(()->feed(new AnnexBStream(new Packets()),join(sps,pps,nal(0x94,0x80)),1));
        fails(()->{AnnexBStream p = new AnnexBStream(new Packets());feed(p,nal(),4);p.finish();});
        byte[] oversized = new byte[AvcPackets.MAX_BYTES];
        Arrays.fill(oversized,(byte)0x80);
        fails(()->feed(new AnnexBStream(new Packets()),join(sps,pps,idr,oversized),12889));
        byte[] real = Files.readAllBytes(Paths.get(args[0]));
        check(real.length==211,"two-frame evidence size");
        Packets reference = new Packets();
        int[] sizes={21,9,101,80};
        int at=0;
        for (int i=0;i<sizes.length;i++) {
            reference.send(Arrays.copyOfRange(real,at,at+sizes[i]),i>=2);
            at+=sizes[i];
        }
        for(int n=1;n<=real.length;n++) roundTrip(real,reference,n);
        if (args.length>1) compareCodecFrames(args[1]);
        System.out.println("AnnexBStream byte splits, multislice, size/error limits and 500RR capture passed");
    }

    private static void compareCodecFrames(String file) throws Exception {
        Packets expected=new Packets();
        AvcPackets codec=new AvcPackets(expected);
        ByteArrayOutputStream raw=new ByteArrayOutputStream();
        try (DataInputStream in=new DataInputStream(Files.newInputStream(Paths.get(file)))) {
            int count=in.readInt();
            check(count>1 && count<=1000,"fixture count");
            for(int i=0;i<count;i++) {
                int len=in.readInt();
                check(len>0 && len<=AvcPackets.MAX_BYTES,"fixture length");
                byte[] b=new byte[len];
                in.readFully(b);
                codec.accept(b,false);
                raw.write(b);
            }
            check(in.read()==-1,"fixture EOF");
        }
        // Duplicated parameter sets, if emitted by an encoder, are valid and deliberately
        // transmitted by the stream parser. This fixture uses only one GOP and one config.
        for (int n:new int[]{1,2,13,1027,65536}) roundTrip(raw.toByteArray(),expected,n);
        System.out.println("Real codec packet boundaries match for "+expected.pictures.size()+" parameter sets / pictures");
    }
}
