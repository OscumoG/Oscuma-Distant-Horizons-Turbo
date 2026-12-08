package oscuma.dhturbo;

import com.google.gson.JsonElement;
import com.mojang.serialization.Codec;
import com.mojang.serialization.JsonOps;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.RegistryDataLoader;
import net.minecraft.resources.RegistryOps;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplateManager;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;

import java.io.*;
import java.lang.reflect.Modifier;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.*;

/**
 * A conservative identity for persisted synthetic output. Capture is cheap and belongs to world registration;
 * compute performs potentially intensive bounded codec/file work once per context/restart on a Turbo worker,
 * outside tick threads, using captured generation resources only.
 * Any unavailable codec/resource, unsupported runtime or exhausted budget MUST disable persistence for that context.
 */
public final class TurboCacheFingerprint {
    // Streamed bytes do not remain in memory. Captured extra NBT has its own smaller budget.
    private static final long MAX_STREAM_BYTES=2L*1024*1024*1024,MAX_CODE_BYTES=512L*1024*1024;
    private static final long MAX_CAPTURED_NBT_BYTES=128L*1024*1024,MAX_TEMPLATE_NBT_BYTES=128L*1024*1024;
    private static final int MAX_TEMPLATES=32768,MAX_RESOURCES=100_000;
    private static final long TIME_LIMIT_SECONDS=120,TIME_LIMIT=Duration.ofSeconds(TIME_LIMIT_SECONDS).toNanos();
    private static final Map<Class<?>,String> CODE_HASHES=new HashMap<>();
    // This release preserves the v0.2.8 terrain/codec semantics. Only this exact delivered JAR
    // is an accepted upgrade source. Remove this alias if any terrain semantics change.
    private static final String COMPATIBLE_V028_CODE="610ff60dd6a7759993cef4debdfc70dff66c175f17b44f3d9d3cd914a79a11e5";
    private static final String COMPATIBLE_V029_CODE="73de585476e12e904785ceb4fa366c2ea84d6eba1a22e0762ed154b354710969";
    // Vanilla 26.3 references this absent asset. getOrCreate caches an empty fallback during
    // real world generation; the fallback disappears on restart and never contributes geometry.
    private static final Identifier V028_EMPTY_FALLBACK=Identifier.parse("minecraft:ancient_city/walls/intact_horizontal_wall_stairs_5");
    private TurboCacheFingerprint() {}

    /** effectiveOptions must include vegetation mode, structure enablement and the complete material mapping. */
    public static Snapshot capture(ServerLevel level,Map<String,String> effectiveOptions) throws IOException {
        if(!(level.getChunkSource().getGenerator() instanceof NoiseBasedChunkGenerator generator))
            throw new IOException("Persistent Turbo cache requires a noise generator");
        var options=new TreeMap<>(effectiveOptions);
        options.put("world.uuid",level.getWorld().getUID().toString());
        options.put("world.dimension",level.dimension().identifier().toString());
        options.put("world.seed",Long.toString(level.getSeed()));
        options.put("world.minY",Integer.toString(level.getMinY()));
        options.put("world.height",Integer.toString(level.getHeight()));
        options.put("paper.flat-bedrock",Boolean.toString(level.paperConfig().environment.generateFlatBedrock));
        options.put("world.generate-structures",Boolean.toString(level.getServer().getWorldGenSettings().options().generateStructures()));
        options.put("server.version",level.getServer().server.getVersion());
        // Paper replaces vanilla placement salts with these effective per-world fields. Capture values, not paths
        // to spigot.yml: inheritance/defaults and custom world salts must affect the cache identity too.
        var placement=level.getChunkSource().getGeneratorState().config;
        try{
            for(var field:placement.getClass().getFields()){
                if(Modifier.isStatic(field.getModifiers()))continue;
                Object value=field.get(placement);
                if(value!=null&&!(value instanceof Number||value instanceof Boolean||value instanceof String||value instanceof Enum<?>))
                    throw new IOException("Unsupported placement setting "+field.getName());
                options.put("spigot."+field.getName(),String.valueOf(value));
            }
        }catch(IllegalAccessException e){throw new IOException("Cannot capture placement configuration",e);}
        return new Snapshot(level.registryAccess(),generator,level.dimensionType(),level.getServer().getResourceManager(),
                level.getStructureTemplateManager(),Collections.unmodifiableSortedMap(options));
    }

    public static final class Snapshot {
        private final RegistryAccess registries;
        private final NoiseBasedChunkGenerator generator;
        private final DimensionType dimension;
        private final ResourceManager resources;
        private final StructureTemplateManager templates;
        private final SortedMap<String,String> options;
        private String result;
        private String compatibleV028;
        private String compatibleV028Alternate;
        private String compatibleV029;
        private IOException failure;
        private Snapshot(RegistryAccess registries,NoiseBasedChunkGenerator generator,DimensionType dimension,
                         ResourceManager resources,StructureTemplateManager templates,SortedMap<String,String> options){
            this.registries=registries;this.generator=generator;this.dimension=dimension;this.resources=resources;
            this.templates=templates;this.options=options;
        }

        /** Worker-only. Memoized per registered context; a failure remains closed until registration/reload. */
        public synchronized String compute() throws IOException {
            if(result!=null)return result;
            if(failure!=null)throw failure;
            try{
                var hash=new Hash();
                hash.textVariants("Oscuma synthetic generation fingerprint v3","Oscuma synthetic generation fingerprint v2",
                    "Oscuma synthetic generation fingerprint v3");
                hash.textVariants(codeHash(TurboCacheFingerprint.class,hash),COMPATIBLE_V028_CODE,COMPATIBLE_V029_CODE);
                hash.text(codeHash(NoiseBasedChunkGenerator.class,hash));
                hash.phase="generation options and registries";
                hash.number(options.size());
                for(var option:options.entrySet()){hash.text(option.getKey());hash.text(option.getValue());}
                var ops=RegistryOps.create(JsonOps.INSTANCE,registries);
                hash.json(encoded(ChunkGenerator.CODEC,generator,ops));
                hash.json(encoded(DimensionType.DIRECT_CODEC,dimension,ops));

                // Holder references inside a generator codec only name their targets. Include every actual world
                // registry value and every static/dynamic tag so changed density/material/biome/features cannot alias.
                var data=new ArrayList<RegistryDataLoader.RegistryData<?>>();
                data.addAll(RegistryDataLoader.WORLD_REGISTRIES);data.addAll(RegistryDataLoader.DIMENSION_REGISTRIES);
                data.sort(Comparator.comparing(entry->entry.key().identifier().toString()));
                hash.number(data.size());
                for(var definition:data){hash.check();registry(hash,definition,registries,ops);}
                var all=new TreeMap<String,Registry<?>>();
                for(Registry<?> registry:BuiltInRegistries.REGISTRY)all.put(registry.key().identifier().toString(),registry);
                registries.registries().forEach(entry->all.put(entry.key().identifier().toString(),entry.value()));
                hash.number(all.size());
                for(var entry:all.entrySet()){
                    hash.text(entry.getKey());
                    var tags=entry.getValue().getTags().sorted(Comparator.comparing(t->t.key().location().toString())).toList();
                    hash.number(tags.size());
                    for(var tag:tags){
                        hash.text(tag.key().location().toString());
                        var values=tag.stream().map(holder->holder.unwrapKey().orElseThrow().identifier().toString()).sorted().toList();
                        hash.number(values.size());for(String value:values)hash.text(value);
                    }
                }

                // Minecraft rejects an empty resource path. Enumerate concrete server-data roots.
                // Registry codecs and resolved tags above cover effective registry state; resource stacks
                // additionally preserve content and pack precedence, including overridden tag/structure files.
                var packs=resources.listPacks().toList();hash.number(packs.size());
                for(var pack:packs)hash.text(pack.packId());
                var active=new TreeMap<String,List<net.minecraft.server.packs.resources.Resource>>();
                hash.phase="resource manifest";
                int resourceCount=0;
                for(String prefix:List.of("worldgen","dimension","dimension_type","structure","tags",
                        "function","loot_table","predicate","item_modifier","trial_spawner")){
                    hash.check();
                    for(var entry:resources.listResourceStacks(prefix,id->true).entrySet()){
                        String id=entry.getKey().toString();
                        var previous=active.get(id);
                        if(previous==null&&active.size()>=MAX_RESOURCES)
                            throw new IOException("Fingerprint resource manifest exceeds "+MAX_RESOURCES+" identifiers");
                        resourceCount+=entry.getValue().size()-(previous==null?0:previous.size());
                        if(resourceCount>MAX_RESOURCES)throw new IOException("Fingerprint resource manifest exceeds "+MAX_RESOURCES+" stack entries");
                        active.put(id,List.copyOf(entry.getValue()));
                    }
                }
                hash.number(active.size());
                hash.phase="resource contents";
                for(var entry:active.entrySet()){
                    hash.check();hash.text(entry.getKey());hash.number(entry.getValue().size());
                    for(var resource:entry.getValue()){
                        hash.text(resource.sourcePackId());
                        try(InputStream stream=resource.open()){hash.text(hash.stream(stream,16L*1024*1024));}
                    }
                }

                // Keep source-backed and meaningful in-memory overrides. Vanilla's getOrCreate also
                // inserts empty, source-less fallbacks: their temporary presence is not a terrain change.
                var listedIds=new TreeSet<Identifier>(Comparator.comparing(Identifier::toString));
                hash.phase="structure manifest";
                try(var listed=templates.listTemplates()){
                    for(var iterator=listed.iterator();iterator.hasNext();){
                        hash.check();Identifier id=iterator.next();
                        if(!listedIds.contains(id)&&listedIds.size()>=MAX_TEMPLATES)
                            throw new IOException("Fingerprint structure manifest exceeds "+MAX_TEMPLATES+" identifiers");
                        listedIds.add(id);
                    }
                }
                var currentIds=new TreeSet<>(listedIds);
                var legacyIds=new TreeSet<>(listedIds);
                var emptyTemplate=new StructureTemplate().save(new CompoundTag());
                var capturedExtra=new HashMap<Identifier,CompoundTag>();
                for(var entry:templates.structureRepository.entrySet()){
                    hash.check();
                    if(entry.getValue().isEmpty()||listedIds.contains(entry.getKey()))continue;
                    if(legacyIds.size()>=MAX_TEMPLATES)
                        throw new IOException("Fingerprint structure manifest exceeds "+MAX_TEMPLATES+" identifiers");
                    var nbt=entry.getValue().orElseThrow().save(new CompoundTag());
                    hash.retainExtra(nbt,entry.getKey());
                    capturedExtra.put(entry.getKey(),nbt);legacyIds.add(entry.getKey());
                    if(!nbt.equals(emptyTemplate))currentIds.add(entry.getKey());
                }
                var alternateIds=new TreeSet<>(legacyIds);
                boolean canToggleFallback=!listedIds.contains(V028_EMPTY_FALLBACK)
                    &&(!capturedExtra.containsKey(V028_EMPTY_FALLBACK)||capturedExtra.get(V028_EMPTY_FALLBACK).equals(emptyTemplate));
                if(canToggleFallback){
                    if(!alternateIds.remove(V028_EMPTY_FALLBACK))alternateIds.add(V028_EMPTY_FALLBACK);
                }
                var identifiers=new TreeSet<>(legacyIds);identifiers.addAll(alternateIds);
                if(identifiers.size()>MAX_TEMPLATES)throw new IOException("Fingerprint structure manifest exceeds "+MAX_TEMPLATES+" identifiers");
                hash.phase="structure contents";
                hash.numberVariants(currentIds.size(),legacyIds.size(),alternateIds.size());
                for(var id:identifiers){
                    hash.check();
                    hash.select((currentIds.contains(id)?9:0)|(legacyIds.contains(id)?2:0)|(alternateIds.contains(id)?4:0));
                    hash.text(id.toString());
                    CompoundTag nbt=capturedExtra.get(id);
                    if(nbt==null){
                        if(id.equals(V028_EMPTY_FALLBACK)&&!listedIds.contains(id))nbt=emptyTemplate;
                        else nbt=captureTemplate(templates,id,hash);
                    }
                    hash.nbt(nbt);
                }
                hash.select(15);hash.check();
                String current=hash.finish();compatibleV028=hash.finishCompatible();
                compatibleV028Alternate=canToggleFallback?hash.finishAlternate():null;
                compatibleV029=hash.finishV029();result=current;return result;
            }catch(IOException e){failure=e;throw e;}
            catch(RuntimeException|LinkageError e){failure=new IOException("Generation fingerprint is unavailable",e);throw failure;}
        }

        /** The same generation resources/options with only the known v0.2.8 code digest substituted. */
        public synchronized String compatibleV028() throws IOException {compute();return compatibleV028;}
        public synchronized String compatibleV028Alternate() throws IOException {compute();return compatibleV028Alternate;}
        public synchronized String compatibleV029() throws IOException {compute();return compatibleV029;}
    }

    /** Preserve existing overrides and failures; uncached source reads must not warm the entire native cache. */
    private static CompoundTag captureTemplate(StructureTemplateManager templates,Identifier id,Hash hash)throws IOException{
        hash.check();
        var cached=templates.structureRepository.get(id);
        var loaded=cached==null?templates.tryLoad(id):cached;
        hash.check();
        var template=loaded.orElseThrow(()->new IOException("Cannot fingerprint structure template "+id));
        CompoundTag nbt=template.save(new CompoundTag());
        hash.checkTemplate(nbt,id);
        return nbt;
    }

    private static <T> void registry(Hash hash,RegistryDataLoader.RegistryData<T> definition,RegistryAccess access,
                                     RegistryOps<JsonElement> ops) throws IOException {
        hash.text(definition.key().identifier().toString());
        var optional=access.lookup(definition.key());
        if(optional.isEmpty()){hash.text("absent");return;}
        var entries=optional.get().entrySet().stream().sorted(Comparator.comparing(entry->entry.getKey().identifier().toString())).toList();
        hash.number(entries.size());
        for(var entry:entries){
            hash.check();hash.text(entry.getKey().identifier().toString());hash.json(encoded(definition.elementCodec(),entry.getValue(),ops));
        }
    }
    private static <T> JsonElement encoded(Codec<T> codec,T value,RegistryOps<JsonElement> ops) throws IOException {
        var encoded=codec.encodeStart(ops,value);
        if(encoded.error().isPresent())throw new IOException("Generation codec failed: "+encoded.error().orElseThrow().message());
        return encoded.result().orElseThrow(()->new IOException("Generation codec returned no value"));
    }

    private static synchronized String codeHash(Class<?> anchor,Hash budget) throws IOException {
        String cached=CODE_HASHES.get(anchor);if(cached!=null)return cached;
        try{
            var source=anchor.getProtectionDomain().getCodeSource();
            if(source==null||!source.getLocation().getProtocol().equals("file"))throw new IOException("Unverifiable runtime code source");
            Path path=Path.of(source.getLocation().toURI());
            MessageDigest digest=sha256();long read=0;
            if(Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS)){
                try(InputStream stream=Files.newInputStream(path)){read=digestStream(stream,digest,budget,MAX_CODE_BYTES,false);}
            }else if(Files.isDirectory(path,LinkOption.NOFOLLOW_LINKS)){
                try(var files=Files.walk(path)){
                    var ordered=files.filter(Files::isRegularFile).sorted(Comparator.comparing(p->path.relativize(p).toString())).toList();
                    if(ordered.size()>100_000)throw new IOException("Runtime code directory exceeds fingerprint limits");
                    for(Path file:ordered){
                        if(Files.isSymbolicLink(file))throw new IOException("Runtime code contains a symlink");
                        byte[] name=path.relativize(file).toString().replace(File.separatorChar,'/').getBytes(StandardCharsets.UTF_8);
                        digest.update((byte)(name.length>>>24));digest.update((byte)(name.length>>>16));digest.update((byte)(name.length>>>8));digest.update((byte)name.length);digest.update(name);
                        MessageDigest one=sha256();
                        try(InputStream stream=Files.newInputStream(file)){read+=digestStream(stream,one,budget,MAX_CODE_BYTES-read,false);}
                        digest.update(one.digest());
                    }
                }
            }else throw new IOException("Runtime code source is unavailable");
            if(read==0)throw new IOException("Runtime code source is empty");
            String value=HexFormat.of().formatHex(digest.digest());CODE_HASHES.put(anchor,value);return value;
        }catch(URISyntaxException|SecurityException e){throw new IOException("Cannot fingerprint runtime code",e);}
    }

    private static long digestStream(InputStream stream,MessageDigest digest,Hash budget,long limit,boolean counted) throws IOException {
        byte[] buffer=new byte[32*1024];long bytes=0;
        for(int count;(count=stream.read(buffer))!=-1;){
            budget.check();bytes+=count;if(bytes>limit)throw new IOException("Fingerprint resource exceeds size limit");
            if(counted)budget.spend(count);digest.update(buffer,0,count);
        }
        return bytes;
    }

    private static final class Hash {
        private final long deadline=System.nanoTime()+TIME_LIMIT;
        private final MessageDigest digest=sha256();
        private final MessageDigest compatibleDigest=sha256();
        private final MessageDigest alternateDigest=sha256();
        private final MessageDigest v029Digest=sha256();
        private int selected=15;
        private final DataOutputStream out;
        private long bytes,capturedNbtBytes;
        private String phase="runtime code";
        Hash(){
            out=new DataOutputStream(new OutputStream(){
                @Override public void write(int value) throws IOException {
                    spend(1);if((selected&1)!=0)digest.update((byte)value);
                    if((selected&2)!=0)compatibleDigest.update((byte)value);if((selected&4)!=0)alternateDigest.update((byte)value);
                    if((selected&8)!=0)v029Digest.update((byte)value);
                }
                @Override public void write(byte[] value,int offset,int length) throws IOException {
                    spend(length);if((selected&1)!=0)digest.update(value,offset,length);
                    if((selected&2)!=0)compatibleDigest.update(value,offset,length);if((selected&4)!=0)alternateDigest.update(value,offset,length);
                    if((selected&8)!=0)v029Digest.update(value,offset,length);
                }
            });
        }
        void check() throws IOException {
            if(Thread.currentThread().isInterrupted())throw new IOException("Generation fingerprint interrupted during "+phase);
            if(System.nanoTime()>deadline)throw new IOException("Generation fingerprint exceeded "+TIME_LIMIT_SECONDS+" seconds during "+phase);
        }
        void spend(int count) throws IOException {
            bytes+=count;
            if(bytes>MAX_STREAM_BYTES)throw new IOException("Generation fingerprint stream exceeded "+MAX_STREAM_BYTES+" bytes during "+phase+" (read "+bytes+")");
        }
        long checkTemplate(CompoundTag nbt,Identifier id)throws IOException{
            check();long size=nbt.sizeInBytes();
            if(size<0||size>MAX_TEMPLATE_NBT_BYTES)
                throw new IOException("Fingerprint structure NBT exceeds "+MAX_TEMPLATE_NBT_BYTES+" bytes: "+id);
            return size;
        }
        void retainExtra(CompoundTag nbt,Identifier id)throws IOException{
            long size=checkTemplate(nbt,id);
            if(size>MAX_CAPTURED_NBT_BYTES-capturedNbtBytes)
                throw new IOException("Fingerprint retained extra NBT exceeds "+MAX_CAPTURED_NBT_BYTES+" bytes at "+id);
            capturedNbtBytes+=size;
        }
        void number(int number) throws IOException {out.writeInt(number);}
        void select(int mask){if(mask<1||mask>15)throw new IllegalArgumentException("Invalid digest selection");selected=mask;}
        void numberVariants(int current,int compatible,int alternate)throws IOException{
            check();spend(4);digestNumber(digest,current);digestNumber(compatibleDigest,compatible);digestNumber(alternateDigest,alternate);digestNumber(v029Digest,current);
        }
        void text(String value) throws IOException {
            check();byte[] encoded=Objects.requireNonNull(value).getBytes(StandardCharsets.UTF_8);number(encoded.length);out.write(encoded);
        }
        void textVariants(String current,String compatible,String v029) throws IOException {
            check();
            byte[] a=Objects.requireNonNull(current).getBytes(StandardCharsets.UTF_8);
            byte[] b=Objects.requireNonNull(compatible).getBytes(StandardCharsets.UTF_8);
            byte[] c=Objects.requireNonNull(v029).getBytes(StandardCharsets.UTF_8);
            spend(4+Math.max(a.length,Math.max(b.length,c.length)));
            digestText(digest,a);digestText(compatibleDigest,b);digestText(alternateDigest,b);digestText(v029Digest,c);
        }
        private static void digestNumber(MessageDigest target,int n){target.update((byte)(n>>>24));target.update((byte)(n>>>16));target.update((byte)(n>>>8));target.update((byte)n);}
        private static void digestText(MessageDigest target,byte[] value){
            digestNumber(target,value.length);target.update(value);
        }
        String stream(InputStream stream,long limit) throws IOException {
            var resource=sha256();long bytes=digestStream(stream,resource,this,limit,true);
            return bytes+":"+HexFormat.of().formatHex(resource.digest());
        }
        void json(JsonElement json) throws IOException {
            check();
            if(json.isJsonObject()){
                out.writeByte('{');var fields=json.getAsJsonObject().entrySet().stream().sorted(Map.Entry.comparingByKey()).toList();number(fields.size());
                for(var field:fields){text(field.getKey());json(field.getValue());}
            }else if(json.isJsonArray()){
                out.writeByte('[');number(json.getAsJsonArray().size());for(var value:json.getAsJsonArray())json(value);
            }else {out.writeByte('v');text(json.toString());}
        }
        void nbt(Tag tag) throws IOException {
            check();out.writeByte(tag.getId());
            if(tag instanceof CompoundTag compound){
                var keys=compound.keySet().stream().sorted().toList();number(keys.size());
                for(String key:keys){text(key);nbt(compound.get(key));}
            }else if(tag instanceof ListTag list){number(list.size());for(Tag item:list)nbt(item);}
            else tag.write(out);
        }
        String finish() throws IOException {out.flush();return HexFormat.of().formatHex(digest.digest());}
        String finishCompatible() throws IOException {out.flush();return HexFormat.of().formatHex(compatibleDigest.digest());}
        String finishAlternate() throws IOException {out.flush();return HexFormat.of().formatHex(alternateDigest.digest());}
        String finishV029() throws IOException {out.flush();return HexFormat.of().formatHex(v029Digest.digest());}
    }
    private static MessageDigest sha256(){
        try{return MessageDigest.getInstance("SHA-256");}catch(NoSuchAlgorithmException impossible){throw new AssertionError(impossible);}
    }
}
