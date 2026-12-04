package dev.faraway.k7q4m9.lod.mesh;

import dev.faraway.k7q4m9.mixin.WeightedVariantsAccess;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.client.model.geom.builders.UVPair;
import net.minecraft.client.renderer.block.dispatch.BlockStateModel;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.renderer.texture.MissingTextureAtlasSprite;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.tags.BlockTags;
import net.minecraft.util.RandomSource;
import net.minecraft.util.random.Weighted;
import net.minecraft.world.level.block.state.BlockState;

/** Session-local texture IDs. Zero in a GPU appearance means no texture. */
public final class TextureMaterial {
    public static final int UNKNOWN=80;
    public static final int MAX_MATERIALS=65_535;
    public static final int PLANE_MODE_SHIFT=16, PLANE_LEAF_SHIFT=18, PLANE_CANOPY=1<<26;
    private static final int LAVA_SURFACE=81,LAVA_FLOW=82;
    private static final Identifier LAVA_SPRITE=Identifier.withDefaultNamespace("block/lava_still");
    private static final Identifier LAVA_FLOW_SPRITE=Identifier.withDefaultNamespace("block/lava_flow");
    private static final String[] NETHER_SPRITES={
        "netherrack","bedrock","basalt_top","basalt_side","polished_basalt_top","polished_basalt_side","blackstone","blackstone_top","gravel",
        "soul_sand","soul_soil","crimson_nylium","crimson_nylium_side","warped_nylium","warped_nylium_side",
        "nether_wart_block","warped_wart_block","magma","obsidian","crying_obsidian","glowstone","shroomlight",
        "nether_bricks","red_nether_bricks","chiseled_nether_bricks","cracked_nether_bricks",
        "gilded_blackstone","polished_blackstone","polished_blackstone_bricks","cracked_polished_blackstone_bricks",
        "chiseled_polished_blackstone","crimson_stem","crimson_stem_top","warped_stem","warped_stem_top",
        "crimson_fungus","warped_fungus","nether_quartz_ore","nether_gold_ore","ancient_debris_top","ancient_debris_side"
    };
    private static final String[] WOODS={"oak","spruce","birch","jungle","acacia","dark_oak","mangrove","cherry","pale_oak","bamboo","crimson","warped","poplar"};
    private static final String[] SPRITES=new String[80];
    private static final java.util.Map<String,Integer> INDICES=new java.util.HashMap<>();
    private record ModelMaterial(net.minecraft.resources.Identifier sprite,TextureVariantRules.Rule variants) {}
    private static final java.util.Map<ModelMaterial,Integer> MODEL_INDICES=new java.util.HashMap<>();
    private static final TextureVariantRules.Rule[] VARIANTS=new TextureVariantRules.Rule[MAX_MATERIALS];
    private static final java.util.Map<Identifier,Integer> SPRITE_INDICES=new java.util.HashMap<>();
    private static final java.util.Set<String> MODEL_WARNINGS=new java.util.HashSet<>();
    private static final java.util.Map<BlockState,int[]> MODEL_STATES=new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.Map<BlockState,Boolean> PLANE_TINTS=new java.util.HashMap<>();
    private static final java.util.Map<BlockState,int[]> MODEL_TINTS=new java.util.HashMap<>();
    private static final java.util.Map<BlockState,PlantAppearance> PLANT_APPEARANCES=new java.util.HashMap<>();
    private static final java.util.BitSet MODEL_LEAVES=new java.util.BitSet();
    private static final int MAX_LAYERS=8;
    private static final int LAYERED=1<<31;
    private record Layer(int material,int uvTransform,int tint) {}
    private record LayerStack(BlockState state,List<Layer> layers) {}
    private static final java.util.Map<LayerStack,Integer> LAYERED_IDS=new java.util.HashMap<>();
    private static final java.util.concurrent.atomic.AtomicReferenceArray<LayerStack> LAYERS=
        new java.util.concurrent.atomic.AtomicReferenceArray<>(MAX_MATERIALS);
    record LayerColors(int base,List<Integer> overlays) {}
    static boolean isLayered(int material){return material>UNKNOWN && material<MAX_MATERIALS && LAYERS.get(material)!=null;}
    public record PlantAppearance(int material,int tintIndex) {}
    private static final PlantAppearance NO_PLANT_APPEARANCE=new PlantAppearance(UNKNOWN,-1);
    private static final net.minecraft.resources.Identifier[] MODEL_SPRITES=new net.minecraft.resources.Identifier[MAX_MATERIALS];
    private static int nextModel=LAVA_FLOW+1,revision;
    private static volatile boolean netherMaterials;
    private static final java.util.concurrent.atomic.AtomicReferenceArray<BlockState> REPRESENTATIVES=new java.util.concurrent.atomic.AtomicReferenceArray<>(MAX_MATERIALS);
    public static synchronized BlockState stateForMaterial(int material) {
        if(material<0||material>=REPRESENTATIVES.length())return null;
        if(REPRESENTATIVES.get(material)!=null)return REPRESENTATIVES.get(material);
        if(material==UNKNOWN || material>=SPRITES.length && material!=LAVA_SURFACE && material!=LAVA_FLOW)return null;
        return switch(material){case 0->net.minecraft.world.level.block.Blocks.GRASS_BLOCK.defaultBlockState();case 1->net.minecraft.world.level.block.Blocks.SAND.defaultBlockState();case 2->net.minecraft.world.level.block.Blocks.STONE.defaultBlockState();case 3->net.minecraft.world.level.block.Blocks.SNOW_BLOCK.defaultBlockState();case 4->net.minecraft.world.level.block.Blocks.TERRACOTTA.defaultBlockState();case 81,82->net.minecraft.world.level.block.Blocks.LAVA.defaultBlockState();default->{String name=SPRITES[material];var block=BuiltInRegistries.BLOCK.getValue(Identifier.withDefaultNamespace(name));yield block==null||block==net.minecraft.world.level.block.Blocks.AIR?null:block.defaultBlockState();}};
    }
    static {
        var names=new java.util.ArrayList<String>(java.util.List.of("grass_block_top","sand","stone","snow","terracotta","oak_planks","oak_log","oak_leaves","cobblestone","dirt","sandstone","bricks","spruce_log","birch_log","jungle_log","acacia_log","dark_oak_log","mangrove_log","cherry_log","pale_oak_log","spruce_leaves","birch_leaves","jungle_leaves","acacia_leaves","dark_oak_leaves","mangrove_leaves","cherry_leaves","pale_oak_leaves"));
        for(String wood:WOODS) if(!wood.equals("oak")) names.add(wood+"_planks");
        names.add("farmland"); names.add("farmland_moist");
        for(String wood:WOODS) { names.add(wood+"_door_bottom"); names.add(wood+"_door_top"); }
        for(String metal:new String[]{"iron","copper","exposed_copper","weathered_copper","oxidized_copper"}) { names.add(metal+"_door_bottom"); names.add(metal+"_door_top"); }
        names.add("stone_bricks"); names.add("smooth_stone");
        if(names.size()>80) throw new IllegalStateException("Texture material palette exhausted");
        java.util.Arrays.fill(SPRITES,"stone");
        for(int i=0;i<names.size();i++) { SPRITES[i]=names.get(i); INDICES.put(names.get(i),i); SPRITE_INDICES.put(Identifier.withDefaultNamespace("block/"+names.get(i)),i); }
        SPRITE_INDICES.put(LAVA_SPRITE,LAVA_SURFACE);
        SPRITE_INDICES.put(LAVA_FLOW_SPRITE,LAVA_FLOW);
    }
    private TextureMaterial() {}
    public static int terrain(int color) {
        return switch(color) { case 0xd8c38a -> 1; case 0x92928c -> 2; case 0xe7edf0 -> 3; case 0xb86b40 -> 4; default -> 0; };
    }
    public static int block(BlockState state) { return block(state,3); }
    public static int block(BlockState state,int face) {int material=resolveBlock(state,face);if(material>=0&&material<REPRESENTATIVES.length()&&REPRESENTATIVES.get(material)==null)REPRESENTATIVES.compareAndSet(material,null,state);return material;}
    private static int resolveBlock(BlockState state,int face) {
        if(state.is(net.minecraft.world.level.block.Blocks.LAVA))return lavaFace(face,state.getFluidState().isSource());
        var client=net.minecraft.client.Minecraft.getInstance();
        if(client!=null && client.level!=null) {
            int[] resolved=MODEL_STATES.get(state);
            if(resolved!=null)return resolved[face];
            synchronized(TextureMaterial.class) {
                return MODEL_STATES.computeIfAbsent(state,TextureMaterial::resolveModel)[face];
            }
        }
        return fallbackBlock(state,face);
    }
    private static int fallbackBlock(BlockState state,int face) {
        String name=BuiltInRegistries.BLOCK.getKey(state.getBlock()).getPath();
        if(netherMaterials) {
            boolean cap=face==2 || face==3;
            String sprite=switch(name) {
                case "basalt","polished_basalt","ancient_debris" -> name+(cap?"_top":"_side");
                case "crimson_stem","warped_stem" -> cap?name+"_top":name;
                case "blackstone" -> cap?"blackstone_top":name;
                case "crimson_nylium","warped_nylium" -> face==2?"netherrack":face==3?name:name+"_side";
                case "magma_block" -> "magma";
                default -> name;
            };
            synchronized(TextureMaterial.class) {
                Integer known=SPRITE_INDICES.get(Identifier.withDefaultNamespace("block/"+sprite));
                if(known!=null)return known;
            }
        }
        if(state.getBlock() instanceof net.minecraft.world.level.block.FarmlandBlock) {
            if(face!=3) return 9;
            return INDICES.get(state.getValue(net.minecraft.world.level.block.FarmlandBlock.MOISTURE)>0?"farmland_moist":"farmland");
        }
        if(state.getBlock() instanceof net.minecraft.world.level.block.DoorBlock) {
            String sprite=name+(state.getValue(net.minecraft.world.level.block.DoorBlock.HALF)==net.minecraft.world.level.block.state.properties.DoubleBlockHalf.UPPER?"_top":"_bottom");
            return INDICES.getOrDefault(sprite,UNKNOWN);
        }
        if(name.contains("leaves")) return leafForLog(logType(name));
        if(name.contains("log") || name.contains("wood") || name.contains("stem")) return logType(name);
        for(String wood:WOODS) if(name.startsWith(wood+"_") && (name.endsWith("_planks") || name.endsWith("_stairs") || name.endsWith("_slab") || name.endsWith("_fence") || name.endsWith("_fence_gate") || name.endsWith("_pressure_plate"))) return INDICES.get(wood+"_planks");
        if(name.contains("cobblestone")) return 8;
        if(name.contains("sandstone")) return 10;
        if(name.contains("sand")) return 1;
        if(name.contains("snow")) return 3;
        if(name.contains("terracotta")) return 4;
        if(name.startsWith("stone_brick")) return INDICES.get("stone_bricks");
        if(name.startsWith("smooth_stone")) return INDICES.get("smooth_stone");
        if(name.contains("brick")) return 11;
        if(name.contains("dirt") || name.contains("mud")) return 9;
        if(name.contains("grass")) return 0;
        if(name.equals("stone") || name.startsWith("stone_") || name.startsWith("smooth_stone")) return 2;
        return UNKNOWN;
    }
    private static int[] resolveModel(BlockState state) {
        int[] result=new int[6]; java.util.Arrays.fill(result,UNKNOWN);
        var client=net.minecraft.client.Minecraft.getInstance();
        var models=client.getModelManager().getBlockStateModelSet();
        var model=models.get(state);
        boolean vanillaLeaves=isLeaf(state) && BuiltInRegistries.BLOCK.getKey(state.getBlock()).getNamespace().equals("minecraft");
        if(model==models.missingModel()) {
            warnMaterial(state,-1,"missing block model");
            if(netherMaterials||vanillaLeaves)for(int face=0;face<result.length;face++)result[face]=fallbackBlock(state,face);
            return result;
        }
        var parts=TextureVariantRules.parts(model);
        var faces=TextureVariantRules.quads(parts);
        var rule=vanillaLeaves?TextureVariantRules.Rule.NONE:TextureVariantRules.fromModel(model,faces);
        var tints=new int[6];
        for(int f=0;f<tints.length;f++)tints[f]=vanillaLeaves||faces[f]==null?-1:faces[f].materialInfo().tintIndex();
        var particle=model.particleMaterial().sprite();
        var fallback=particle.atlasLocation().equals(TextureAtlas.LOCATION_BLOCKS)?particle.contents().name():null;
        for(int face=0;face<faces.length;face++) {
            var stack=TextureVariantRules.layers(parts,face,faces[face],fallback);
            var layers=stack.quads();
            if(layers.size()>1){
                if(stack.truncated())warnMaterial(state,face,"more than eight coincident layers");
                int layered=registerBakedLayers(state,layers);
                if(layered!=UNKNOWN){
                    result[face]=layered;tints[face]=layers.getFirst().materialInfo().tintIndex();
                    continue;
                }
                // Palette overflow leaves the actual base visible.
                faces[face]=layers.getFirst();tints[face]=faces[face].materialInfo().tintIndex();
            }
            if(vanillaLeaves && layers.isEmpty()){
                result[face]=fallbackBlock(state,face);
                continue;
            }
            var sprite=faces[face]==null?null:TextureVariantRules.spriteName(faces[face]);
            if(!usableSprite(sprite)) sprite=fallback;
            if(!usableSprite(sprite)) {
                warnMaterial(state,face,"no usable block-atlas sprite");
                if(netherMaterials)result[face]=fallbackBlock(state,face);
                continue;
            }
            int material=registerModelSprite(sprite,rule.forSprite(sprite,faces));
            if(material==UNKNOWN) {
                warnMaterial(state,face,"palette full for "+sprite);
                // A valid log model can still use its existing bark material if
                // the only missing entry is a new end-grain or bark variant.
                if(state.is(BlockTags.LOGS)) {
                    var bark=usableSprite(fallback)?SPRITE_INDICES.get(fallback):null;
                    material=bark!=null?bark:fallbackBlock(state,face);
                }
            }
            if(material!=UNKNOWN && isLeaf(state) && !MODEL_LEAVES.get(material)){
                MODEL_LEAVES.set(material);revision++;
            }
            result[face]=material==UNKNOWN && netherMaterials?fallbackBlock(state,face):material;
        }
        MODEL_TINTS.put(state,tints);
        return result;
    }

    private static int registerBakedLayers(BlockState state,List<BakedQuad> quads) {
        var layers=new ArrayList<Layer>(quads.size());
        for(var quad:quads){
            int material=registerModelSprite(TextureVariantRules.spriteName(quad),TextureVariantRules.Rule.NONE);
            if(material==UNKNOWN)return UNKNOWN;
            layers.add(new Layer(material,TextureVariantRules.describe(quad).transform(),quad.materialInfo().tintIndex()));
        }
        return registerLayers(state,layers);
    }

    private static int registerLayers(BlockState state,List<Layer> layers) {
        var stack=new LayerStack(state,List.copyOf(layers));
        Integer id=LAYERED_IDS.get(stack);
        if(id!=null)return id;
        if(nextModel>=MAX_MATERIALS)return UNKNOWN;
        int index=nextModel++;
        MODEL_SPRITES[index]=sprite(layers.getFirst().material());
        VARIANTS[index]=TextureVariantRules.Rule.NONE;
        if(isLeaf(state))MODEL_LEAVES.set(index);
        LAYERS.set(index,stack);
        LAYERED_IDS.put(stack,index);
        revision++;
        return index;
    }

    static LayerColors layerColors(int material,int fallback,DecorationMeshBuilder.BlockTint tint,net.minecraft.core.BlockPos position) {
        if(material<=LAVA_FLOW||material>=MAX_MATERIALS)return null;
        var stack=LAYERS.get(material);
        if(stack==null)return null;
        var layers=stack.layers();
        int base=layerColor(stack.state(),layers.getFirst().tint(),fallback,tint,position);
        List<Integer> overlays=List.of();
        for(int i=1;i<layers.size();i++)if(layers.get(i).tint()>=0){
            var colors=new ArrayList<Integer>(layers.size()-1);
            for(int j=1;j<layers.size();j++)colors.add(layerColor(stack.state(),layers.get(j).tint(),fallback,tint,position));
            overlays=List.copyOf(colors);
            break;
        }
        return new LayerColors(base,overlays);
    }

    private static int layerColor(BlockState state,int layer,int fallback,DecorationMeshBuilder.BlockTint tint,
                                  net.minecraft.core.BlockPos position) {
        return layer<0?0xffffff:tint==null?fallback:tint.color(state,position,layer);
    }

    private static boolean usableSprite(Identifier sprite) {
        return sprite!=null && !sprite.equals(MissingTextureAtlasSprite.getLocation());
    }

    private static void warnMaterial(BlockState state,int face,String reason) {
        if(MODEL_WARNINGS.size()>=32) return;
        var block=BuiltInRegistries.BLOCK.getKey(state.getBlock());
        if(MODEL_WARNINGS.add(block+" "+reason)) dev.faraway.k7q4m9.client.FarAwayClient.LOGGER.warn(
            "FarAway material resolution block={} state={} face={} reason={}",block,state,face,reason);
    }

    public static int lavaSurface() { return LAVA_SURFACE; }
    public static synchronized int planeWaterMaterial() {
        return registerModelSprite(Identifier.withDefaultNamespace("block/water_still"),TextureVariantRules.Rule.NONE);
    }
    public static int planeWater() {
        int material=planeWaterMaterial();
        return material==UNKNOWN?0:material|(3<<PLANE_MODE_SHIFT);
    }
    /** Mode 0: baked fallback, 1: untinted, 2: tinted cutout, 3: opaque LOD water. */
    public static synchronized int planeSurface(BlockState state,int fallback) {
        if(state==null) {
            if(fallback==UNKNOWN || fallback<0 || fallback>=MAX_MATERIALS)return 0;
            return fallback|((fallback==0?2:1)<<PLANE_MODE_SHIFT);
        }
        int material=block(state,3);
        if(material==UNKNOWN)return 0;
        if(state.is(net.minecraft.world.level.block.Blocks.GRASS_BLOCK))return material|(2<<PLANE_MODE_SHIFT);
        // Non-grass tinted models need a dedicated tint source, not their map color.
        boolean tinted=PLANE_TINTS.computeIfAbsent(state,s -> {
            var client=net.minecraft.client.Minecraft.getInstance();
            if(client==null || client.level==null)return isLeaf(s);
            var faces=TextureVariantRules.quads(client.getModelManager().getBlockStateModelSet().get(s));
            return faces[3]!=null && faces[3].materialInfo().tintIndex()>=0;
        });
        return tinted?0:material|(1<<PLANE_MODE_SHIFT);
    }
    public static int lavaFace(int face,boolean source) { return face==3 && source?LAVA_SURFACE:LAVA_FLOW; }

    private static int registerModelSprite(Identifier name,TextureVariantRules.Rule variants) {
        var key=new ModelMaterial(name,variants);
        Integer existing=MODEL_INDICES.get(key);
        if(existing!=null) return existing;
        Integer sameSprite=SPRITE_INDICES.get(name);
        if(sameSprite!=null && materialVariants(sameSprite).equals(variants)) return sameSprite;
        if(nextModel>=MODEL_SPRITES.length) return sameSprite==null?UNKNOWN:sameSprite;
        int index=nextModel++;
        MODEL_SPRITES[index]=name;
        VARIANTS[index]=variants;
        MODEL_INDICES.put(key,index);
        SPRITE_INDICES.putIfAbsent(name,index);
        revision++;
        return index;
    }

    private static TextureVariantRules.Rule materialVariants(int index) {
        var rule = VARIANTS[index];
        if (rule != null) return rule;
        if (index >= UNKNOWN || INDICES.getOrDefault(SPRITES[index], -1) != index) return TextureVariantRules.Rule.NONE;

        // The approximate terrain palette stores sprite names rather than block states.
        String name = SPRITES[index];
        String block = name.endsWith("_top") ? name.substring(0, name.length() - 4) : name;
        var state = BuiltInRegistries.BLOCK.getValue(net.minecraft.resources.Identifier.withDefaultNamespace(block)).defaultBlockState();
        var model = net.minecraft.client.Minecraft.getInstance().getModelManager().getBlockStateModelSet().get(state);
        var faces = TextureVariantRules.quads(model);
        rule = TextureVariantRules.fromModel(model, faces).forSprite(sprite(index), faces);
        VARIANTS[index] = rule;
        return rule;
    }

    public static synchronized int tintIndex(BlockState state,int face) {
        var tints=MODEL_TINTS.get(state);
        return tints==null?-1:tints[face];
    }

    public static synchronized PlantAppearance plantAppearance(BlockState state) {
        var client=net.minecraft.client.Minecraft.getInstance();
        if(client==null || client.level==null)return NO_PLANT_APPEARANCE;
        return PLANT_APPEARANCES.computeIfAbsent(state,key -> {
            var models=client.getModelManager().getBlockStateModelSet();
            var model=models.get(key);
            if(model==models.missingModel())return NO_PLANT_APPEARANCE;
            var parts=new ArrayList<BlockStateModelPart>();
            model.collectParts(RandomSource.create(0),parts);
            for(var part:parts)for(var quad:part.getQuads(null)){
                if(!quad.materialInfo().sprite().atlasLocation().equals(TextureAtlas.LOCATION_BLOCKS))continue;
                var sprite=TextureVariantRules.spriteName(quad);
                if(usableSprite(sprite))
                    return new PlantAppearance(registerModelSprite(sprite,TextureVariantRules.Rule.NONE),quad.materialInfo().tintIndex());
            }
            return NO_PLANT_APPEARANCE;
        });
    }

    public record GpuTable(int revision,byte[] data) {}

    /** One RGBA32UI texel for the header, then two per material and one per variant. */
    public static synchronized GpuTable gpuTable(TextureAtlas atlas) {
        int count=nextModel;
        int materialCapacity=Math.max(512,Integer.highestOneBit(count-1)<<1);
        int variantStart=1+materialCapacity*2;
        var choices=new ArrayList<TextureVariantRules.Choice>();
        var layers=new ArrayList<Layer>();
        var offsets=new java.util.HashMap<List<TextureVariantRules.Choice>,Integer>();
        var variants=new int[count*4];
        for(int material=0;material<count;material++) {
            int i=material*4;
            if(MODEL_LEAVES.get(material))variants[i+3]=1<<30;
            var stack=LAYERS.get(material);
            if(stack!=null){
                variants[i]=layers.size();variants[i+1]=stack.layers().size();variants[i+3]|=LAYERED;
                layers.addAll(stack.layers());
                continue;
            }
            var rule=materialVariants(material);
            if(rule.choices().isEmpty())continue;
            int offset=offsets.computeIfAbsent(rule.choices(),entries -> {
                int index=variantStart+choices.size();
                choices.addAll(entries);
                return index;
            });
            variants[i]=offset;
            variants[i+1]=rule.choices().size();
            variants[i+2]=rule.choices().getLast().endWeight();
            variants[i+3]|=rule.faceMask();
        }
        int layerStart=variantStart+choices.size();
        var data=java.nio.ByteBuffer.allocate((layerStart+layers.size())*16).order(java.nio.ByteOrder.nativeOrder());
        data.putInt(count).position(16);
        for(int material=0;material<count;material++) {
            var sprite=atlas.getSprite(sprite(material));
            data.putFloat(sprite.getU0()).putFloat(sprite.getV0()).putFloat(sprite.getU1()).putFloat(sprite.getV1());
            int i=material*4;
            data.putInt(variants[i]+((variants[i+3]&LAYERED)!=0?layerStart:0));
            data.putInt(variants[i+1]).putInt(variants[i+2]).putInt(variants[i+3]);
        }
        data.position(variantStart*16);
        for(var choice:choices)data.putInt(choice.transforms()).putInt(choice.endWeight()).putLong(0);
        for(var layer:layers)data.putInt(layer.material()).putInt(layer.uvTransform()).putLong(0);
        return new GpuTable(revision,data.array());
    }

    public static synchronized int revision() { return revision; }
    public static synchronized net.minecraft.resources.Identifier sprite(int index) {
        if(index==LAVA_SURFACE) return LAVA_SPRITE;
        if(index==LAVA_FLOW) return LAVA_FLOW_SPRITE;
        return MODEL_SPRITES[index]!=null?MODEL_SPRITES[index]:net.minecraft.resources.Identifier.withDefaultNamespace("block/"+(index<SPRITES.length?SPRITES[index]:"stone"));
    }
    public static synchronized void beginWorld(boolean nether) {
        netherMaterials=nether;
        resetModels();
    }

    public static synchronized void resetModels() {
        for(int index:LAYERED_IDS.values())LAYERS.set(index,null);
        LAYERED_IDS.clear();
        MODEL_STATES.clear(); MODEL_TINTS.clear(); PLANT_APPEARANCES.clear(); MODEL_LEAVES.clear(); PLANE_TINTS.clear(); MODEL_INDICES.clear(); MODEL_WARNINGS.clear();for(int i=0;i<REPRESENTATIVES.length();i++)REPRESENTATIVES.set(i,null);
        SPRITE_INDICES.values().removeIf(index -> index>LAVA_FLOW);
        java.util.Arrays.fill(VARIANTS,null); java.util.Arrays.fill(MODEL_SPRITES,null);
        nextModel=LAVA_FLOW+1;
        if(netherMaterials)for(String sprite:NETHER_SPRITES)
            registerModelSprite(Identifier.withDefaultNamespace("block/"+sprite),TextureVariantRules.Rule.NONE);
        revision++;
    }
    public static int logType(String name) {
        if(name.contains("cherry")) return 18;
        if(name.contains("spruce") || name.contains("taiga") || name.equals("grove")) return 12;
        if(name.contains("birch")) return 13;
        if(name.contains("jungle")) return 14;
        if(name.contains("acacia") || name.contains("savanna")) return 15;
        if(name.contains("dark_oak") || name.contains("dark_forest")) return 16;
        if(name.contains("mangrove")) return 17;
        if(name.contains("pale_oak") || name.contains("pale_garden")) return 19;
        return 6;
    }
    public static boolean isLeaf(BlockState state) {
        return state.getBlock() instanceof net.minecraft.world.level.block.LeavesBlock || state.is(net.minecraft.tags.BlockTags.LEAVES);
    }
    public static int leafForLog(int log) { return log>=12 && log<=19?log+8:7; }

    /** UV transforms taken from Minecraft's baked, weighted blockstate variants. */
    static final class TextureVariantRules {
        static final Direction[] FACES = {Direction.WEST, Direction.EAST, Direction.DOWN, Direction.UP, Direction.NORTH, Direction.SOUTH};
        static final int VARIANT_CAPACITY = 256;
        private static final float EPSILON = 0.0001f;

        record Choice(int transforms, int endWeight) {}

        record Rule(List<Choice> choices, int faceMask) {
            static final Rule NONE = new Rule(List.of(), 0);

            Rule forSprite(Identifier sprite, BakedQuad[] faces) {
                int mask = faceMask;
                for (int face = 0; face < faces.length; face++) {
                    if (faces[face] == null || !sprite.equals(spriteName(faces[face]))) mask &= ~(1 << face);
                }
                return mask == 0 ? NONE : new Rule(choices, mask);
            }
        }

        private record Face(Identifier sprite, float plane, int transform) {}

        private TextureVariantRules() {}

        static Rule fromModel(BlockStateModel model, BakedQuad[] reference) {
            if (model instanceof WeightedVariantsAccess access) {
                return fromVariants(access.faraway$getVariants().unwrap(), reference);
            }
            return Rule.NONE;
        }

        static Rule fromVariants(List<Weighted<BlockStateModel>> variants, BakedQuad[] reference) {
            if (variants.size() < 2 || variants.size() > VARIANT_CAPACITY) return Rule.NONE;
            var referenceFaces = new Face[FACES.length];
            int eligibleFaces = 0;
            for (int face = 0; face < FACES.length; face++) {
                referenceFaces[face] = describe(reference[face]);
                if (referenceFaces[face] != null) eligibleFaces |= 1 << face;
            }

            var choices = new ArrayList<Choice>(variants.size());
            int endWeight = 0;
            int differences = 0;
            for (var variant : variants) {
                if (variant.weight() <= 0) continue;
                var quads = quads(variant.value());
                int transforms = 0;
                for (int face = 0; face < FACES.length; face++) {
                    if ((eligibleFaces & (1 << face)) == 0) continue;
                    Face base = referenceFaces[face];
                    Face alternative = describe(quads[face]);
                    if (alternative == null || !base.sprite().equals(alternative.sprite())
                        || Math.abs(base.plane() - alternative.plane()) > EPSILON) {
                        eligibleFaces &= ~(1 << face);
                        continue;
                    }
                    transforms |= alternative.transform() << (face * 3);
                }
                if (!choices.isEmpty()) differences |= choices.getFirst().transforms() ^ transforms;
                endWeight = Math.addExact(endWeight, variant.weight());
                choices.add(new Choice(transforms, endWeight));
            }

            for (int face = 0; face < FACES.length; face++) {
                if (((differences >>> (face * 3)) & 7) == 0) eligibleFaces &= ~(1 << face);
            }
            return eligibleFaces == 0 ? Rule.NONE : new Rule(List.copyOf(choices), eligibleFaces);
        }

        static List<BlockStateModelPart> parts(BlockStateModel model) {
            var parts=new ArrayList<BlockStateModelPart>();
            model.collectParts(RandomSource.create(0),parts);
            return parts;
        }
        static BakedQuad[] quads(BlockStateModel model) {return quads(parts(model));}
        static BakedQuad[] quads(List<BlockStateModelPart> parts) {
            var faces = new BakedQuad[FACES.length];
            for (int face = 0; face < FACES.length; face++) {
                Direction direction = FACES[face];
                for (var part : parts) {
                    var quads = part.getQuads(direction);
                    if (quads.isEmpty()) quads = part.getQuads(null).stream().filter(q -> q.direction() == direction).toList();
                    if (quads.isEmpty()) continue;
                    var quad = quads.getFirst();
                    if (quad.materialInfo().sprite().atlasLocation().equals(TextureAtlas.LOCATION_BLOCKS)) {
                        faces[face] = quad;
                        break;
                    }
                }
            }
            return faces;
        }

        record CoincidentLayers(List<BakedQuad> quads,boolean truncated) {
            private static final CoincidentLayers NONE=new CoincidentLayers(List.of(),false);
        }

        static CoincidentLayers layers(List<BlockStateModelPart> parts,int face,BakedQuad first,Identifier particle) {
            var reference=describe(first);
            if(reference==null)return CoincidentLayers.NONE;
            var direction=FACES[face];
            var matching=new ArrayList<BakedQuad>();
            for(var part:parts){
                addLayers(matching,part.getQuads(direction),direction,reference.plane());
                addLayers(matching,part.getQuads(null),direction,reference.plane());
            }
            if(matching.size()<2)return CoincidentLayers.NONE;
            int particleLayer=-1,opaqueLayer=-1;
            for(int i=matching.size()-1;i>=0;i--){
                var quad=matching.get(i);
                if(particleLayer<0 && spriteName(quad).equals(particle))particleLayer=i;
                var alpha=quad.materialInfo().sprite().contents().transparency();
                if(opaqueLayer<0 && !alpha.hasTransparent() && !alpha.hasTranslucent())opaqueLayer=i;
            }
            int base=opaqueLayer>=0?opaqueLayer:particleLayer>=0?particleLayer:matching.size()-1;
            var ordered=new ArrayList<BakedQuad>(Math.min(MAX_LAYERS,matching.size()));
            ordered.add(matching.remove(base));
            // Earlier emitted coplanar cutouts cover later ones in the block model.
            // Keep the frontmost overlays when applying the bound and composite back to front.
            int kept=Math.min(MAX_LAYERS-1,matching.size());
            for(int i=kept-1;i>=0;i--)ordered.add(matching.get(i));
            return new CoincidentLayers(ordered,matching.size()>kept);
        }

        private static void addLayers(List<BakedQuad> layers,List<BakedQuad> candidates,Direction direction,float plane) {
            for(var quad:candidates){
                if(quad.direction()!=direction || !quad.materialInfo().sprite().atlasLocation().equals(TextureAtlas.LOCATION_BLOCKS))continue;
                var desc=describe(quad);
                if(desc!=null && usableSprite(desc.sprite()) && Math.abs(desc.plane()-plane)<=EPSILON)layers.add(quad);
            }
        }

        static Identifier spriteName(BakedQuad quad) {
            return quad.materialInfo().sprite().contents().name();
        }

        /** Match the quad's UVs against the eight symmetries of a square. */
        private static Face describe(BakedQuad quad) {
            if (quad == null) return null;
            var sprite = quad.materialInfo().sprite();
            float width = sprite.getU1() - sprite.getU0();
            float height = sprite.getV1() - sprite.getV0();
            if (width <= 0 || height <= 0) return null;
            var axis = quad.direction().getAxis();
            float plane = quad.position0().get(axis.ordinal());
            int candidates = 0xff;
            int corners = 0;
            for (int vertex = 0; vertex < 4; vertex++) {
                var position = quad.position(vertex);
                if (Math.abs(position.get(axis.ordinal()) - plane) > EPSILON) return null;
                int x = edge(axis == Direction.Axis.X ? position.z() : position.x());
                int y = edge(axis == Direction.Axis.Y ? position.z() : position.y());
                long uv = quad.packedUV(vertex);
                int u = edge((UVPair.unpackU(uv) - sprite.getU0()) / width);
                int v = edge((UVPair.unpackV(uv) - sprite.getV0()) / height);
                if (x < 0 || y < 0 || u < 0 || v < 0) return null;
                corners |= 1 << (x + y * 2);
                for (int transform = 0; transform < 8; transform++) {
                    boolean swap = (transform & 4) != 0;
                    int mappedU = (swap ? y : x) ^ (transform & 1);
                    int mappedV = (swap ? x : y) ^ ((transform >>> 1) & 1);
                    if (mappedU != u || mappedV != v) candidates &= ~(1 << transform);
                }
            }
            if (corners != 15 || candidates == 0) return null;
            return new Face(sprite.contents().name(), plane, Integer.numberOfTrailingZeros(candidates));
        }

        private static int edge(float value) {
            if (Math.abs(value) <= EPSILON) return 0;
            if (Math.abs(value - 1) <= EPSILON) return 1;
            return -1;
        }
    }
}
