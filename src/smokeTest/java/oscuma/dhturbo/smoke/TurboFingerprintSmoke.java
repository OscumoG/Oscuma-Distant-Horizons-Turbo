package oscuma.dhturbo.smoke;

import no.jckf.dhsupport.core.DhSupport;
import org.bukkit.World;
import org.bukkit.craftbukkit.CraftWorld;

import java.lang.reflect.Field;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Map;
import java.util.Properties;
import java.util.TreeMap;
import java.util.Collections;

import static oscuma.dhturbo.smoke.TurboSmokePlugin.*;

/** Test-only side-by-side fingerprint execution; never mutates or reads LOD rows. */
final class TurboFingerprintSmoke {
    private static final String TYPE="oscuma.dhturbo.TurboCacheFingerprint";
    static void run(TurboSmokePlugin owner,DhSupport dh,World world,String baseline)throws Exception{
        require(Boolean.getBoolean("oscuma.turbo.smoke")&&world.getName().equals("oscuma-turbo-smoke")
                &&"127.0.0.1".equals(owner.getServer().getIp()),"Refusing a non-disposable fingerprint fixture");
        Path jar=Path.of(baseline).toRealPath();
        require(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(jar)))
                .equals("610ff60dd6a7759993cef4debdfc70dff66c175f17b44f3d9d3cd914a79a11e5"),"Wrong baseline fingerprint code");
        Object service=field(dh,"turbo");
        Map<?,?> worlds=(Map<?,?>)field(service,"worlds");
        Object context=worlds.get(world.getUID());
        var getter=context.getClass().getDeclaredMethod("fingerprint");getter.setAccessible(true);
        Object snapshot=getter.invoke(context);
        Map<String,String> options=(Map<String,String>)field(snapshot,"options");
        describe(owner,snapshot,"before");
        String current=(String)snapshot.getClass().getMethod("compute").invoke(snapshot);
        String compatible=(String)snapshot.getClass().getMethod("compatibleV028").invoke(snapshot);
        String oldComputed;
        var props=new Properties();props.putAll(options);
        try(var loader=new URLClassLoader(new URL[]{jar.toUri().toURL()},service.getClass().getClassLoader()){
            @Override protected Class<?> loadClass(String name,boolean resolve)throws ClassNotFoundException{
                if(!name.equals(TYPE)&&!name.startsWith(TYPE+"$"))return super.loadClass(name,resolve);
                synchronized(getClassLoadingLock(name)){
                    Class<?> found=findLoadedClass(name);if(found==null)found=findClass(name);
                    if(resolve)resolveClass(found);return found;
                }
            }
        }){
            Class<?> old=loader.loadClass(TYPE);
            Object oldSnapshot=old.getMethod("capture",net.minecraft.server.level.ServerLevel.class,Map.class)
                    .invoke(null,((CraftWorld)world).getHandle(),options);
            oldComputed=(String)oldSnapshot.getClass().getMethod("compute").invoke(oldSnapshot);
            var constructor=oldSnapshot.getClass().getDeclaredConstructors()[0];constructor.setAccessible(true);
            for(String distance:new String[]{"2","-1","10"}){
                var changed=new TreeMap<>(options);changed.put("spigot.viewDistance",distance);
                Object variant=constructor.newInstance(field(oldSnapshot,"registries"),field(oldSnapshot,"generator"),
                        field(oldSnapshot,"dimension"),field(oldSnapshot,"resources"),field(oldSnapshot,"templates"),
                        Collections.unmodifiableSortedMap(changed));
                String digest=(String)variant.getClass().getMethod("compute").invoke(variant);
                props.setProperty("result.old.viewDistance."+distance,digest);
                owner.getLogger().info("FINGERPRINT_VARIANT spigot.viewDistance="+distance+" hash="+digest);
            }
            world.getChunkAtAsync(8000*4+1,-8000*4+1,false).get(120,java.util.concurrent.TimeUnit.SECONDS);
            for(int x=0;x<4;x++)for(int z=0;z<4;z++)
                world.getChunkAtAsync(9000*4+x,-9000*4+z,false).get(120,java.util.concurrent.TimeUnit.SECONDS);
            describe(owner,snapshot,"after_existing_chunks");
            Object afterLoad=constructor.newInstance(field(oldSnapshot,"registries"),field(oldSnapshot,"generator"),
                    field(oldSnapshot,"dimension"),field(oldSnapshot,"resources"),field(oldSnapshot,"templates"),
                    Collections.unmodifiableSortedMap(new TreeMap<>(options)));
            String afterHash=(String)afterLoad.getClass().getMethod("compute").invoke(afterLoad);
            props.setProperty("result.old.afterExistingChunkLoad",afterHash);
            owner.getLogger().info("FINGERPRINT_EXISTING_LOAD chunks=17 generate=false hash="+afterHash);
            var code=old.getDeclaredField("CODE_HASHES");code.setAccessible(true);
            owner.getLogger().info("FINGERPRINT_OLD_CODE "+code.get(null));
        }
        props.setProperty("result.current",current);props.setProperty("result.compatible",compatible);
        props.setProperty("result.oldComputed",oldComputed);
        var code=Class.forName(TYPE,true,service.getClass().getClassLoader()).getDeclaredField("CODE_HASHES");code.setAccessible(true);
        owner.getLogger().info("FINGERPRINT_CURRENT_CODE "+code.get(null));
        owner.getLogger().info("SMOKE_FINGERPRINT current="+current+" compatible="+compatible+" old_computed="+oldComputed
                +" alias_equals_old="+compatible.equals(oldComputed));
        try(var output=Files.newOutputStream(owner.getDataFolder().toPath().toAbsolutePath().getParent().getParent().resolve("fingerprint.properties"))){
            props.store(output,"Disposable fingerprint comparison");
        }
    }
    private static Object field(Object target,String name)throws Exception{
        Field field=target.getClass().getDeclaredField(name);field.setAccessible(true);return field.get(target);
    }
    static void capture(TurboSmokePlugin owner,DhSupport dh,World world,String phase)throws Exception{
        Object service=field(dh,"turbo");
        Object context=((Map<?,?>)field(service,"worlds")).get(world.getUID());
        var getter=context.getClass().getDeclaredMethod("fingerprint");getter.setAccessible(true);
        Object snapshot=getter.invoke(context);
        Map<String,String> options=(Map<String,String>)field(snapshot,"options");
        describe(owner,snapshot,phase);
        var constructor=snapshot.getClass().getDeclaredConstructors()[0];constructor.setAccessible(true);
        Object independent=constructor.newInstance(field(snapshot,"registries"),field(snapshot,"generator"),
                field(snapshot,"dimension"),field(snapshot,"resources"),field(snapshot,"templates"),
                Collections.unmodifiableSortedMap(new TreeMap<>(options)));
        String hash=(String)independent.getClass().getMethod("compute").invoke(independent);
        var props=new Properties();props.putAll(options);props.setProperty("result.hash",hash);
        try(var output=Files.newOutputStream(owner.getDataFolder().toPath().toAbsolutePath().getParent().getParent()
                .resolve("fingerprint-"+phase+".properties"))){props.store(output,"Independent snapshot; service memo was not changed");}
        owner.getLogger().info("SMOKE_FINGERPRINT_CAPTURE phase="+phase+" hash="+hash);
    }
    private static void describe(TurboSmokePlugin owner,Object snapshot,String phase)throws Exception{
        var resources=(net.minecraft.server.packs.resources.ResourceManager)field(snapshot,"resources");
        var templates=(net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplateManager)field(snapshot,"templates");
        var listed=new java.util.TreeSet<String>();
        try(var ids=templates.listTemplates()){ids.forEach(id->listed.add(id.toString()));}
        var extra=new java.util.TreeSet<String>();
        var present=new java.util.TreeSet<String>();
        var empty=new java.util.TreeSet<String>();
        templates.structureRepository.forEach((id,value)->{if(value.isPresent()&&!listed.contains(id.toString()))extra.add(id.toString());});
        templates.structureRepository.forEach((id,value)->(value.isPresent()?present:empty).add(id.toString()));
        var sources=new java.util.TreeSet<String>();
        for(String prefix:java.util.List.of("worldgen","dimension","dimension_type","structure","tags","function",
                "loot_table","predicate","item_modifier","trial_spawner"))
            resources.listResourceStacks(prefix,id->true).values().forEach(stack->stack.forEach(value->sources.add(value.sourcePackId())));
        var props=new Properties();
        props.setProperty("packs",resources.listPacks().map(pack->pack.packId()).toList().toString());
        props.setProperty("source.ids",sources.toString());props.setProperty("templates.listed",String.join("\n",listed));
        props.setProperty("templates.present",String.join("\n",present));props.setProperty("templates.empty",String.join("\n",empty));
        var defaultEmpty=new net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate()
                .save(new net.minecraft.nbt.CompoundTag());
        for(String name:extra){
            var id=net.minecraft.resources.Identifier.parse(name);
            var nbt=templates.structureRepository.get(id).orElseThrow().save(new net.minecraft.nbt.CompoundTag());
            boolean same=nbt.equals(defaultEmpty);
            props.setProperty("extra.default_empty."+name,Boolean.toString(same));
            props.setProperty("extra.nbt."+name,nbt.toString());
            if(name.equals("minecraft:ancient_city/walls/intact_horizontal_wall_stairs_5"))
                require(same,"Observed vanilla fallback is not identical to a default empty template");
            owner.getLogger().info("FINGERPRINT_EXTRA phase="+phase+" id="+name+" default_empty="+same+" nbt="+nbt);
        }
        try(var output=Files.newOutputStream(owner.getDataFolder().toPath().toAbsolutePath().getParent().getParent()
                .resolve("resources-"+phase+".properties"))){props.store(output,"Disposable resource identity evidence");}
        owner.getLogger().info("FINGERPRINT_RESOURCES phase="+phase+" packs="+resources.listPacks().map(pack->pack.packId()).toList()
                +" listed_templates="+listed.size()+" loaded_templates="+templates.structureRepository.size()+" empty_templates="+empty.size()
                +" extra_templates="+extra+" source_ids="+sources);
    }
}
