package dev.faraway.k7q4m9.lod.cache;

import com.google.gson.JsonObject;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.block.state.BlockState;
import java.io.*;
import java.nio.*;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.zip.CRC32;

/** Save-scoped, append-only BlockState identities. Runtime atlas indices never enter this file. */
public final class BlockPalette {
    private static final int MAGIC=0x46415031;
    private static final ThreadLocal<BlockPalette> CURRENT=ThreadLocal.withInitial(()->new BlockPalette(null));
    private final Path path;
    private final Map<String,Integer> ids=new LinkedHashMap<>();
    private final Map<BlockState,Integer> states=new HashMap<>();
    private boolean loaded,invalid,failed;
    private long validLength;
    public BlockPalette(Path path){this.path=path;}
    public static BlockPalette current(){return CURRENT.get();}
    public AutoCloseable bind(){var previous=CURRENT.get();CURRENT.set(this);return ()->CURRENT.set(previous);}
    public synchronized void invalidate(){invalid=true;}
    public synchronized int[] intern(List<BlockState> values) {
        if(invalid)throw new java.util.concurrent.CancellationException("Old world palette");
        var result=new int[values.size()];Arrays.fill(result,-1);
        try {
            load();var appended=new ByteArrayOutputStream();var out=new DataOutputStream(appended);
            for(int i=0;i<values.size();i++){var state=values.get(i);if(state==null)continue;var known=states.get(state);if(known!=null){result[i]=known;continue;}
                String key=canonical(state);Integer id=ids.get(key);if(id==null){id=ids.size();ids.put(key,id);byte[] bytes=key.getBytes(StandardCharsets.UTF_8);var crc=new CRC32();crc.update(bytes);out.writeInt(bytes.length);out.write(bytes);out.writeInt((int)crc.getValue());}states.put(state,id);result[i]=id;}
            if(path!=null&&!failed&&appended.size()>0){if(Files.isSymbolicLink(path.getParent())||Files.isSymbolicLink(path))throw new IOException("Palette path is a symbolic link");Files.createDirectories(path.getParent());try(var channel=FileChannel.open(path,StandardOpenOption.CREATE,StandardOpenOption.WRITE,LinkOption.NOFOLLOW_LINKS)){channel.truncate(validLength);channel.position(validLength);if(validLength==0){var header=ByteBuffer.allocate(4).putInt(MAGIC);header.flip();while(header.hasRemaining())channel.write(header);}var bytes=ByteBuffer.wrap(appended.toByteArray());while(bytes.hasRemaining())channel.write(bytes);channel.force(true);validLength=channel.position();}}
        }catch(IOException e){failed=true;dev.faraway.k7q4m9.client.FarAwayClient.LOGGER.warn("World block palette persistence unavailable; rendering continues with in-memory identities",e);for(int i=0;i<values.size();i++)if(values.get(i)!=null){String key=canonical(values.get(i));int id=ids.computeIfAbsent(key,k->ids.size());states.put(values.get(i),id);result[i]=id;}}
        return result;
    }
    private void load()throws IOException {
        if(loaded)return;loaded=true;if(path==null||!Files.exists(path,LinkOption.NOFOLLOW_LINKS))return;
        if(Files.isSymbolicLink(path.getParent())||Files.isSymbolicLink(path))throw new IOException("Palette path is a symbolic link");
        try(var file=new RandomAccessFile(path.toFile(),"r")){if(file.readInt()!=MAGIC)throw new IOException("Unknown palette format");validLength=4;
            while(file.getFilePointer()<file.length()){try{int size=file.readInt();if(size<1||size>65536)break;byte[] bytes=new byte[size];file.readFully(bytes);int expected=file.readInt();var crc=new CRC32();crc.update(bytes);if((int)crc.getValue()!=expected)break;String key=new String(bytes,StandardCharsets.UTF_8);if(ids.putIfAbsent(key,ids.size())!=null)throw new IOException("Duplicate palette entry");validLength=file.getFilePointer();}catch(EOFException truncated){break;}}
        }
    }
    private static String canonical(BlockState state){var json=new JsonObject();json.addProperty("Name",BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString());var properties=new JsonObject();state.getValues().sorted(Comparator.comparing(e->e.property().getName())).forEach(e->properties.addProperty(e.property().getName(),e.valueName()));if(!properties.isEmpty())json.add("Properties",properties);return json.toString();}
}
