package oscuma.dhturbo;

import java.io.*;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.security.DigestInputStream;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.util.*;
import java.util.regex.Pattern;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.LongAdder;

/**
 * Bounded, disposable storage for fully synthetic sections, separate from DHS's authoritative SQLite database.
 * A hit is only a candidate: callers MUST confirm that all sixteen chunks are absent before reading it, and check
 * them again before publishing it. A fingerprint must cover every input to the detached terrain generator.
 * Invalidation immediately retires in-process leases; physical deletion is deferred to a worker. There is no
 * durable invalidation journal. Source-state checks and fingerprints remain mandatory after
 * restart, including after a shutdown that interrupts maintenance. Constructor/read/write/maintain do disk I/O;
 * begin/invalidate/invalidateWorld/stats/close never acquire the I/O lock or access the filesystem.
 */
public final class TurboDiskCache implements AutoCloseable {
    private static final int MAGIC=0x4f544443,FORMAT=1,HEADER_BYTES=88,CHECKSUM_BYTES=32;
    private static final int MAX_PAYLOAD=32*1024*1024;
    static final int MAX_PENDING_INVALIDATIONS=256;
    private static final Pattern NAME=Pattern.compile("([0-9a-f-]{36})_([0-9a-f]{64})_(-?[0-9]+)_(-?[0-9]+)\\.tdc");

    private record Key(UUID world,String fingerprint,int x,int z) {
        private Key {
            Objects.requireNonNull(world);
            if(fingerprint==null||!fingerprint.matches("[0-9a-f]{64}"))throw new IllegalArgumentException("Invalid cache fingerprint");
        }
        String filename(){return world+"_"+fingerprint+"_"+x+"_"+z+".tdc";}
    }
    /** Opaque request lease. Any invalidation retires outstanding writes, including writes racing an unload. */
    public static final class Ticket {
        private final Key key;
        private final long revision;
        private final TurboDiskCache owner;
        private Ticket(Key key,long revision,TurboDiskCache owner){this.key=key;this.revision=revision;this.owner=owner;}
    }
    public record Entry(int version,int timestamp,byte[] data,byte[] beacons) {
        public Entry {
            Objects.requireNonNull(data);Objects.requireNonNull(beacons);
            if(data.length==0||(long)data.length+beacons.length>MAX_PAYLOAD)throw new IllegalArgumentException("Invalid cache payload size");
            data=data.clone();beacons=beacons.clone();
        }
        @Override public byte[] data(){return data.clone();}
        @Override public byte[] beacons(){return beacons.clone();}
    }
    public record Stats(long hits,long misses,long writes,long invalidations,long failures,int entries,long bytes) {}
    private record Metadata(long created,long used,long bytes) {}
    private record Accounting(int entries,long bytes) {}
    private record Invalidation(long revision,UUID world,Integer x,Integer z) {
        boolean matches(Key key){return world==null||(world.equals(key.world())&&(x==null||(x==key.x()&&z==key.z())));}
    }
    private record Control(long revision,boolean closed,List<Invalidation> pending) {}
    enum IoStage { READ_COMPLETE, BEFORE_FORCE, AFTER_PUBLISH, BEFORE_INVALIDATION_DELETE }
    @FunctionalInterface interface IoObserver { void at(IoStage stage) throws IOException; }
    private static final IoObserver NO_OBSERVER=stage->{};

    private final Path directory;
    private final int maxEntries;
    private final long maxBytes,ttlMillis;
    private final Clock clock;
    // Only disk workers use this lock. No region/global-thread method waits for it.
    private final Object ioLock=new Object();
    private final Map<Key,Metadata> index=new HashMap<>();
    private final AtomicReference<Control> control=new AtomicReference<>(new Control(0,false,List.of()));
    private final LongAdder hits=new LongAdder(),misses=new LongAdder(),writes=new LongAdder(),invalidations=new LongAdder(),failures=new LongAdder();
    private final IoObserver observer;
    private volatile Accounting accounting=new Accounting(0,0);
    private long bytes;

    public TurboDiskCache(Path directory,int maxEntries,long maxBytes,Duration ttl) throws IOException {
        this(directory,maxEntries,maxBytes,ttl,Clock.systemUTC());
    }
    TurboDiskCache(Path directory,int maxEntries,long maxBytes,Duration ttl,Clock clock) throws IOException {
        this(directory,maxEntries,maxBytes,ttl,clock,NO_OBSERVER);
    }
    TurboDiskCache(Path directory,int maxEntries,long maxBytes,Duration ttl,Clock clock,IoObserver observer) throws IOException {
        if(maxEntries<1||maxEntries>100_000||maxBytes<HEADER_BYTES+CHECKSUM_BYTES+1||ttl.isZero()||ttl.isNegative())
            throw new IllegalArgumentException("Invalid disk cache limits");
        this.directory=directory.toAbsolutePath().normalize();this.maxEntries=maxEntries;this.maxBytes=maxBytes;
        this.ttlMillis=ttl.toMillis();this.clock=Objects.requireNonNull(clock);this.observer=Objects.requireNonNull(observer);
        if(ttlMillis<1)throw new IllegalArgumentException("Cache TTL must be at least one millisecond");
        Files.createDirectories(this.directory);
        scan();
    }

    public Ticket begin(UUID world,String fingerprint,int x,int z){
        return new Ticket(new Key(world,fingerprint,x,z),control.get().revision(),this);
    }

    /** Worker only. A concurrent invalidation or close rejects the result even after all bytes were read. */
    public Optional<Entry> read(Ticket ticket){
        if(!current(ticket)){misses.increment();return Optional.empty();}
        synchronized(ioLock){
            maintainLocked();
            if(!current(ticket)||pending(ticket.key)){misses.increment();return Optional.empty();}
            Key key=ticket.key;Metadata metadata=index.get(key);
            if(metadata==null){misses.increment();return Optional.empty();}
            if(expired(metadata.created())){remove(key);misses.increment();return Optional.empty();}
            Path file=directory.resolve(key.filename());
            try{
                long size=Files.size(file),created;
                if(!Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS)||size<HEADER_BYTES+CHECKSUM_BYTES+1||size>MAX_PAYLOAD+HEADER_BYTES+CHECKSUM_BYTES)
                    throw new IOException("Invalid cache file size or type");
                MessageDigest digest=sha256();
                Entry result;
                try(var hashing=new DigestInputStream(new BufferedInputStream(Files.newInputStream(file)),digest);
                    var in=new DataInputStream(hashing)){
                    if(in.readInt()!=MAGIC||in.readInt()!=FORMAT)throw new IOException("Unknown cache format");
                    created=in.readLong();
                    UUID world=new UUID(in.readLong(),in.readLong());
                    byte[] fingerprint=in.readNBytes(32);
                    int x=in.readInt(),z=in.readInt(),version=in.readInt(),timestamp=in.readInt();
                    int dataLength=in.readInt(),beaconLength=in.readInt();
                    if(expired(created)||!world.equals(key.world())||!HexFormat.of().formatHex(fingerprint).equals(key.fingerprint())
                            ||x!=key.x()||z!=key.z()||dataLength<=0||beaconLength<0||(long)dataLength+beaconLength>MAX_PAYLOAD
                            ||HEADER_BYTES+CHECKSUM_BYTES+(long)dataLength+beaconLength!=size)
                        throw new IOException("Invalid cache header");
                    byte[] data=in.readNBytes(dataLength),beacons=in.readNBytes(beaconLength);
                    byte[] actual=digest.digest();hashing.on(false);
                    byte[] checksum=in.readNBytes(CHECKSUM_BYTES);
                    if(data.length!=dataLength||beacons.length!=beaconLength||checksum.length!=CHECKSUM_BYTES
                            ||!MessageDigest.isEqual(actual,checksum)||in.read()!=-1)
                        throw new IOException("Invalid cache checksum");
                    result=new Entry(version,timestamp,data,beacons);
                }
                observer.at(IoStage.READ_COMPLETE);
                if(!current(ticket)||pending(key)){misses.increment();return Optional.empty();}
                if(expired(created)){remove(key);misses.increment();return Optional.empty();}
                bytes+=size-metadata.bytes();index.put(key,new Metadata(created,clock.millis(),size));publishAccounting();
                prune(null,0);
                if(!current(ticket)){misses.increment();return Optional.empty();}
                hits.increment();return Optional.of(result);
            }catch(IOException|RuntimeException e){failures.increment();remove(key);misses.increment();return Optional.empty();}
        }
    }

    /** Worker only. Publication checks the epoch both before and after atomic rename. */
    public boolean write(Ticket ticket,Entry entry){
        Objects.requireNonNull(entry);
        if(!current(ticket))return false;
        synchronized(ioLock){
            maintainLocked();
            if(!current(ticket)||pending(ticket.key))return false;
            long size=HEADER_BYTES+CHECKSUM_BYTES+(long)entry.data.length+entry.beacons.length;
            if(size>maxBytes)return false;
            Key key=ticket.key;
            if(!prune(key,size)||!current(ticket))return false;
            Path temp=null;
            boolean published=false;
            try{
                temp=Files.createTempFile(directory,"turbo-",".tmp");
                long created=clock.millis();
                try(var channel=FileChannel.open(temp,StandardOpenOption.WRITE,StandardOpenOption.TRUNCATE_EXISTING);
                    var hashing=new DigestOutputStream(new BufferedOutputStream(Channels.newOutputStream(channel)),sha256());
                    var out=new DataOutputStream(hashing)){
                    out.writeInt(MAGIC);out.writeInt(FORMAT);out.writeLong(created);
                    out.writeLong(key.world().getMostSignificantBits());out.writeLong(key.world().getLeastSignificantBits());
                    out.write(HexFormat.of().parseHex(key.fingerprint()));out.writeInt(key.x());out.writeInt(key.z());
                    out.writeInt(entry.version());out.writeInt(entry.timestamp());out.writeInt(entry.data.length);out.writeInt(entry.beacons.length);
                    out.write(entry.data);out.write(entry.beacons);out.flush();
                    byte[] checksum=hashing.getMessageDigest().digest();hashing.on(false);out.write(checksum);out.flush();
                    observer.at(IoStage.BEFORE_FORCE);
                    if(!current(ticket))return false;
                    channel.force(true);
                }
                if(!current(ticket))return false;
                // No fallback to a partially visible overwrite on filesystems without atomic rename support.
                Files.move(temp,directory.resolve(key.filename()),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
                temp=null;published=true;
                observer.at(IoStage.AFTER_PUBLISH);
                if(!current(ticket)){remove(key);return false;}
                Metadata previous=index.put(key,new Metadata(created,created,size));
                bytes+=size-(previous==null?0:previous.bytes());publishAccounting();
                if(!current(ticket)){remove(key);return false;}
                writes.increment();return true;
            }catch(IOException|RuntimeException e){failures.increment();if(published)remove(key);return false;}
            finally{if(temp!=null)try{Files.deleteIfExists(temp);}catch(IOException ignored){failures.increment();}}
        }
    }

    public void invalidate(UUID world,int x,int z){enqueue(Objects.requireNonNull(world),x,z);}
    public void invalidateWorld(UUID world){enqueue(Objects.requireNonNull(world),null,null);}

    private void enqueue(UUID world,Integer x,Integer z){
        while(true){
            Control before=control.get();
            if(before.closed())return;
            long revision=before.revision()+1;
            List<Invalidation> next;
            if(before.pending().size()>=MAX_PENDING_INVALIDATIONS||before.pending().stream().anyMatch(item->item.world()==null)){
                // Bounded overload behavior: discard all disposable hints rather than drop an invalidation.
                next=List.of(new Invalidation(revision,null,null,null));
            }else{
                var pending=new ArrayList<>(before.pending());pending.add(new Invalidation(revision,world,x,z));next=List.copyOf(pending);
            }
            if(control.compareAndSet(before,new Control(revision,false,next))){invalidations.increment();return;}
        }
    }

    /** Worker only; may also be called after close to finish best-effort physical deletion. */
    public void maintain(){synchronized(ioLock){maintainLocked();}}
    private void maintainLocked(){
        Control batch=control.get();
        if(batch.pending().isEmpty())return;
        boolean complete=true;
        for(Key key:List.copyOf(index.keySet())){
            if(batch.pending().stream().noneMatch(item->item.matches(key)))continue;
            try{observer.at(IoStage.BEFORE_INVALIDATION_DELETE);}catch(IOException e){failures.increment();complete=false;continue;}
            if(!remove(key))complete=false;
        }
        if(!complete)return; // Keep failed deletions masked so no newer ticket can serve them.
        while(true){
            Control latest=control.get();
            List<Invalidation> remaining=latest.pending().stream().filter(item->item.revision()>batch.revision()).toList();
            if(control.compareAndSet(latest,new Control(latest.revision(),latest.closed(),remaining)))return;
        }
    }
    /** Nonblocking snapshot. Physical entry/byte counts settle when a worker drains invalidations. */
    public Stats stats(){
        Accounting snapshot=accounting;
        return new Stats(hits.sum(),misses.sum(),writes.sum(),invalidations.sum(),failures.sum(),snapshot.entries(),snapshot.bytes());
    }
    @Override public void close(){
        while(true){
            Control before=control.get();
            if(before.closed()||control.compareAndSet(before,new Control(before.revision()+1,true,before.pending())))return;
        }
    }

    private boolean current(Ticket ticket){
        Control state=control.get();
        return ticket!=null&&ticket.owner==this&&!state.closed()&&ticket.revision==state.revision();
    }
    private boolean pending(Key key){return control.get().pending().stream().anyMatch(item->item.matches(key));}
    private void publishAccounting(){accounting=new Accounting(index.size(),bytes);}
    private boolean expired(long created){long now=clock.millis();return created>now||now-created>=ttlMillis;}
    private boolean remove(Key key){
        try{
            Files.deleteIfExists(directory.resolve(key.filename()));
            Metadata removed=index.remove(key);if(removed!=null)bytes-=removed.bytes();publishAccounting();return true;
        }catch(IOException e){failures.increment();return false;}
    }
    /** Reserve a replacement/new entry, evicting the least recently used files until both limits hold. */
    private boolean prune(Key replacing,long reserved){
        for(Key key:List.copyOf(index.keySet()))if(expired(index.get(key).created()))remove(key);
        var oldest=index.entrySet().stream().filter(entry->!entry.getKey().equals(replacing))
                .sorted(Comparator.comparingLong(entry->entry.getValue().used())).map(Map.Entry::getKey).toList();
        int cursor=0;
        while(overBudget(replacing,reserved)){
            if(cursor>=oldest.size())return false;
            remove(oldest.get(cursor++));
        }
        return true;
    }
    private boolean overBudget(Key replacing,long reserved){
        Metadata previous=replacing==null?null:index.get(replacing);
        int count=index.size()+(replacing!=null&&previous==null?1:0);
        return count>maxEntries||bytes-(previous==null?0:previous.bytes())+reserved>maxBytes;
    }
    private void scan() throws IOException {
        try(var paths=Files.list(directory)){
            for(Path path:paths.toList()){
                String name=path.getFileName().toString();
                if(name.startsWith("turbo-")&&name.endsWith(".tmp")){Files.deleteIfExists(path);continue;}
                var match=NAME.matcher(name);if(!match.matches())continue;
                Key key;
                try{key=new Key(UUID.fromString(match.group(1)),match.group(2),Integer.parseInt(match.group(3)),Integer.parseInt(match.group(4)));}
                catch(IllegalArgumentException e){continue;}
                if(!key.filename().equals(name))continue;
                try{
                    long size=Files.size(path),created;
                    if(!Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS)||size<HEADER_BYTES+CHECKSUM_BYTES+1||size>MAX_PAYLOAD+HEADER_BYTES+CHECKSUM_BYTES)
                        throw new IOException("Invalid cache file");
                    try(var in=new DataInputStream(Files.newInputStream(path))){
                        if(in.readInt()!=MAGIC||in.readInt()!=FORMAT)throw new IOException("Unknown cache format");
                        created=in.readLong();
                    }
                    index.put(key,new Metadata(created,created,size));bytes+=size;
                }catch(IOException e){Files.deleteIfExists(path);failures.increment();}
            }
        }
        if(!prune(null,0))throw new IOException("Unable to enforce disk cache limits");
        publishAccounting();
    }
    private static MessageDigest sha256(){
        try{return MessageDigest.getInstance("SHA-256");}catch(NoSuchAlgorithmException impossible){throw new AssertionError(impossible);}
    }
}
