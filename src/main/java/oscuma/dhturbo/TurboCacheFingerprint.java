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

import java.io.*;
import java.lang.reflect.Modifier;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.*;

/**
 * A conservative identity for persisted synthetic output. Capture is cheap and belongs to world registration;
 * compute performs bounded codec/file work on a Turbo worker, using captured generation resources only.
 * Any unavailable codec/resource, unsupported runtime or exhausted budget MUST disable persistence for that context.
 */
public final class TurboCacheFingerprint {
    private static final long MAX_BYTES=128L*1024*1024,MAX_CODE_BYTES=512L*1024*1024;
    private static final long TIME_LIMIT=Duration.ofSeconds(10).toNanos();
    private static final Map<Class<?>,String> CODE_HASHES=new HashMap<>();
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
                hash.text("Oscuma synthetic generation fingerprint v2");
                hash.text(codeHash(TurboCacheFingerprint.class,hash));
                hash.text(codeHash(NoiseBasedChunkGenerator.class,hash));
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
                for(String prefix:List.of("worldgen","dimension","dimension_type","structure","tags",
                        "function","loot_table","predicate","item_modifier","trial_spawner")){
                    hash.check();
                    resources.listResourceStacks(prefix,id->true).forEach((id,stack)->active.put(id.toString(),List.copyOf(stack)));
                    if(active.size()>100_000)throw new IOException("Too many datapack resources for persistent Turbo cache");
                }
                hash.number(active.size());
                int resourceCount=0;
                for(var entry:active.entrySet()){
                    hash.check();hash.text(entry.getKey());hash.number(entry.getValue().size());
                    for(var resource:entry.getValue()){
                        if(++resourceCount>100_000)throw new IOException("Too many datapack stack entries");
                        hash.text(resource.sourcePackId());
                        try(InputStream stream=resource.open()){hash.text(hash.stream(stream,16L*1024*1024));}
                    }
                }

                // Generated overrides and templates installed in memory can supersede datapack NBT. Hash effective
                // templates as well, using sorted compound keys and preserving palette/block/list order.
                var identifiers=new TreeSet<Identifier>(Comparator.comparing(Identifier::toString));
                try(var listed=templates.listTemplates()){listed.forEach(identifiers::add);}
                templates.structureRepository.forEach((id,template)->{if(template.isPresent())identifiers.add(id);});
                if(identifiers.size()>8192)throw new IOException("Too many effective structure templates for persistent Turbo cache");
                hash.number(identifiers.size());
                for(var id:identifiers){
                    hash.check();hash.text(id.toString());
                    var template=templates.get(id).orElseThrow(()->new IOException("Cannot fingerprint structure template "+id));
                    hash.nbt(template.save(new CompoundTag()));
                }
                hash.check();result=hash.finish();return result;
            }catch(IOException e){failure=e;throw e;}
            catch(RuntimeException|LinkageError e){failure=new IOException("Generation fingerprint is unavailable",e);throw failure;}
        }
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
        private final DataOutputStream out;
        private long bytes;
        Hash(){
            out=new DataOutputStream(new DigestOutputStream(new OutputStream(){
                @Override public void write(int value) throws IOException {spend(1);}
                @Override public void write(byte[] value,int offset,int length) throws IOException {spend(length);}
            },digest));
        }
        void check() throws IOException {
            if(Thread.currentThread().isInterrupted()||System.nanoTime()>deadline)throw new IOException("Generation fingerprint budget exhausted");
        }
        void spend(int count) throws IOException {bytes+=count;if(bytes>MAX_BYTES)throw new IOException("Generation fingerprint size budget exhausted");}
        void number(int number) throws IOException {out.writeInt(number);}
        void text(String value) throws IOException {
            check();byte[] encoded=Objects.requireNonNull(value).getBytes(StandardCharsets.UTF_8);number(encoded.length);out.write(encoded);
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
    }
    private static MessageDigest sha256(){
        try{return MessageDigest.getInstance("SHA-256");}catch(NoSuchAlgorithmException impossible){throw new AssertionError(impossible);}
    }
}
