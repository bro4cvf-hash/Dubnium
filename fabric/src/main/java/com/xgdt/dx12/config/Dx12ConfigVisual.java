package com.xgdt.dx12.config;

/**
 * Wave 0A: Clean Extra visual toggles (animations, particles, fog, entity/sky/misc visibility).
 */
final class Dx12ConfigVisual {
    private static final String KEY_ANIM_WATER_STILL = "animWaterStill";
    private static final String KEY_ANIM_WATER_FLOW = "animWaterFlow";
    private static final String KEY_ANIM_LAVA_STILL = "animLavaStill";
    private static final String KEY_ANIM_LAVA_FLOW = "animLavaFlow";
    private static final String KEY_ANIM_FIRE = "animFire";
    private static final String KEY_ANIM_PORTAL = "animPortal";
    private static final String KEY_ANIM_SCULK = "animSculk";
    private static final String KEY_ANIM_BLOCKS_MASTER = "animBlocksMaster";
    private static final String KEY_PARTICLES_MASTER = "particlesMaster";
    private static final String KEY_PARTICLE_BLOCK_BREAK = "particleBlockBreak";
    private static final String KEY_PARTICLE_BLOCK_BREAKING = "particleBlockBreaking";
    private static final String KEY_PARTICLE_RAIN_SPLASH = "particleRainSplash";
    private static final String KEY_FOG_MASTER = "fogMaster";
    private static final String KEY_FOG_OVERWORLD = "fogOverworld";
    private static final String KEY_FOG_NETHER = "fogNether";
    private static final String KEY_FOG_END = "fogEnd";
    private static final String KEY_FOG_WATER = "fogWater";
    private static final String KEY_FOG_LAVA = "fogLava";
    private static final String KEY_FOG_POWDER_SNOW = "fogPowderSnow";
    private static final String KEY_RENDER_ITEM_FRAME = "renderItemFrame";
    private static final String KEY_RENDER_ARMOR_STAND = "renderArmorStand";
    private static final String KEY_RENDER_PAINTING = "renderPainting";
    private static final String KEY_RENDER_PISTON = "renderPiston";
    private static final String KEY_RENDER_BEACON_BEAM = "renderBeaconBeam";
    private static final String KEY_BEACON_BEAM_MAX_HEIGHT = "beaconBeamMaxHeight";
    private static final String KEY_RENDER_PLAYER_NAME_TAG = "renderPlayerNameTag";
    private static final String KEY_RENDER_ARMOR_STAND_NAME_TAG = "renderArmorStandNameTag";
    private static final String KEY_RENDER_ITEM_FRAME_NAME_TAG = "renderItemFrameNameTag";
    private static final String KEY_SKY_SUN = "skySun";
    private static final String KEY_SKY_MOON = "skyMoon";
    private static final String KEY_SKY_STARS = "skyStars";
    private static final String KEY_SKY_GRADIENT = "skyGradient";
    private static final String KEY_RENDER_RAIN_SNOW = "renderRainSnow";
    private static final String KEY_BIOME_COLORS = "biomeColors";
    private static final String KEY_INSTANT_SNEAK = "instantSneak";
    private static final String KEY_PREVENT_POST_SHADERS = "preventPostShaders";

    private final Dx12ConfigStore store;

    private volatile boolean animWaterStill = true;
    private volatile boolean animWaterFlow = true;
    private volatile boolean animLavaStill = true;
    private volatile boolean animLavaFlow = true;
    private volatile boolean animFire = true;
    private volatile boolean animPortal = true;
    private volatile boolean animSculk = true;
    private volatile boolean animBlocksMaster = true;
    private volatile boolean particlesMaster = true;
    private volatile boolean particleBlockBreak = true;
    private volatile boolean particleBlockBreaking = true;
    private volatile boolean particleRainSplash = true;
    private volatile boolean fogMaster = true;
    private volatile boolean fogOverworld = true;
    private volatile boolean fogNether = true;
    private volatile boolean fogEnd = true;
    private volatile boolean fogWater = true;
    private volatile boolean fogLava = true;
    private volatile boolean fogPowderSnow = true;
    private volatile boolean renderItemFrame = true;
    private volatile boolean renderArmorStand = true;
    private volatile boolean renderPainting = true;
    private volatile boolean renderPiston = true;
    private volatile boolean renderBeaconBeam = true;
    private volatile int beaconBeamMaxHeight = 256;
    private volatile boolean renderPlayerNameTag = true;
    private volatile boolean renderArmorStandNameTag = true;
    private volatile boolean renderItemFrameNameTag = true;
    private volatile boolean skySun = true;
    private volatile boolean skyMoon = true;
    private volatile boolean skyStars = true;
    private volatile boolean skyGradient = true;
    private volatile boolean renderRainSnow = true;
    private volatile boolean biomeColors = true;
    private volatile boolean instantSneak = false;
    private volatile boolean preventPostShaders = false;

    Dx12ConfigVisual(Dx12ConfigStore store) {
        this.store = store;
    }

    boolean isAnimWaterStill() { return animWaterStill; }
    void setAnimWaterStill(boolean v) { animWaterStill = v; store.setBool(KEY_ANIM_WATER_STILL, v); }
    boolean isAnimWaterFlow() { return animWaterFlow; }
    void setAnimWaterFlow(boolean v) { animWaterFlow = v; store.setBool(KEY_ANIM_WATER_FLOW, v); }
    boolean isAnimLavaStill() { return animLavaStill; }
    void setAnimLavaStill(boolean v) { animLavaStill = v; store.setBool(KEY_ANIM_LAVA_STILL, v); }
    boolean isAnimLavaFlow() { return animLavaFlow; }
    void setAnimLavaFlow(boolean v) { animLavaFlow = v; store.setBool(KEY_ANIM_LAVA_FLOW, v); }
    boolean isAnimFire() { return animFire; }
    void setAnimFire(boolean v) { animFire = v; store.setBool(KEY_ANIM_FIRE, v); }
    boolean isAnimPortal() { return animPortal; }
    void setAnimPortal(boolean v) { animPortal = v; store.setBool(KEY_ANIM_PORTAL, v); }
    boolean isAnimSculk() { return animSculk; }
    void setAnimSculk(boolean v) { animSculk = v; store.setBool(KEY_ANIM_SCULK, v); }
    boolean isAnimBlocksMaster() { return animBlocksMaster; }
    void setAnimBlocksMaster(boolean v) { animBlocksMaster = v; store.setBool(KEY_ANIM_BLOCKS_MASTER, v); }
    boolean isParticlesMaster() { return particlesMaster; }
    void setParticlesMaster(boolean v) { particlesMaster = v; store.setBool(KEY_PARTICLES_MASTER, v); }
    boolean isParticleBlockBreak() { return particleBlockBreak; }
    void setParticleBlockBreak(boolean v) { particleBlockBreak = v; store.setBool(KEY_PARTICLE_BLOCK_BREAK, v); }
    boolean isParticleBlockBreaking() { return particleBlockBreaking; }
    void setParticleBlockBreaking(boolean v) { particleBlockBreaking = v; store.setBool(KEY_PARTICLE_BLOCK_BREAKING, v); }
    boolean isParticleRainSplash() { return particleRainSplash; }
    void setParticleRainSplash(boolean v) { particleRainSplash = v; store.setBool(KEY_PARTICLE_RAIN_SPLASH, v); }
    boolean isFogMaster() { return fogMaster; }
    void setFogMaster(boolean v) { fogMaster = v; store.setBool(KEY_FOG_MASTER, v); }
    boolean isFogOverworld() { return fogOverworld; }
    void setFogOverworld(boolean v) { fogOverworld = v; store.setBool(KEY_FOG_OVERWORLD, v); }
    boolean isFogNether() { return fogNether; }
    void setFogNether(boolean v) { fogNether = v; store.setBool(KEY_FOG_NETHER, v); }
    boolean isFogEnd() { return fogEnd; }
    void setFogEnd(boolean v) { fogEnd = v; store.setBool(KEY_FOG_END, v); }
    boolean isFogWater() { return fogWater; }
    void setFogWater(boolean v) { fogWater = v; store.setBool(KEY_FOG_WATER, v); }
    boolean isFogLava() { return fogLava; }
    void setFogLava(boolean v) { fogLava = v; store.setBool(KEY_FOG_LAVA, v); }
    boolean isFogPowderSnow() { return fogPowderSnow; }
    void setFogPowderSnow(boolean v) { fogPowderSnow = v; store.setBool(KEY_FOG_POWDER_SNOW, v); }
    boolean isRenderItemFrame() { return renderItemFrame; }
    void setRenderItemFrame(boolean v) { renderItemFrame = v; store.setBool(KEY_RENDER_ITEM_FRAME, v); }
    boolean isRenderArmorStand() { return renderArmorStand; }
    void setRenderArmorStand(boolean v) { renderArmorStand = v; store.setBool(KEY_RENDER_ARMOR_STAND, v); }
    boolean isRenderPainting() { return renderPainting; }
    void setRenderPainting(boolean v) { renderPainting = v; store.setBool(KEY_RENDER_PAINTING, v); }
    boolean isRenderPiston() { return renderPiston; }
    void setRenderPiston(boolean v) { renderPiston = v; store.setBool(KEY_RENDER_PISTON, v); }
    boolean isRenderBeaconBeam() { return renderBeaconBeam; }
    void setRenderBeaconBeam(boolean v) { renderBeaconBeam = v; store.setBool(KEY_RENDER_BEACON_BEAM, v); }
    int getBeaconBeamMaxHeight() { return beaconBeamMaxHeight; }
    void setBeaconBeamMaxHeight(int height) {
        beaconBeamMaxHeight = Dx12ConfigStore.clamp(height, 32, 512);
        store.setInt(KEY_BEACON_BEAM_MAX_HEIGHT, beaconBeamMaxHeight);
    }
    boolean isRenderPlayerNameTag() { return renderPlayerNameTag; }
    void setRenderPlayerNameTag(boolean v) { renderPlayerNameTag = v; store.setBool(KEY_RENDER_PLAYER_NAME_TAG, v); }
    boolean isRenderArmorStandNameTag() { return renderArmorStandNameTag; }
    void setRenderArmorStandNameTag(boolean v) { renderArmorStandNameTag = v; store.setBool(KEY_RENDER_ARMOR_STAND_NAME_TAG, v); }
    boolean isRenderItemFrameNameTag() { return renderItemFrameNameTag; }
    void setRenderItemFrameNameTag(boolean v) { renderItemFrameNameTag = v; store.setBool(KEY_RENDER_ITEM_FRAME_NAME_TAG, v); }
    boolean isSkySun() { return skySun; }
    void setSkySun(boolean v) { skySun = v; store.setBool(KEY_SKY_SUN, v); }
    boolean isSkyMoon() { return skyMoon; }
    void setSkyMoon(boolean v) { skyMoon = v; store.setBool(KEY_SKY_MOON, v); }
    boolean isSkyStars() { return skyStars; }
    void setSkyStars(boolean v) { skyStars = v; store.setBool(KEY_SKY_STARS, v); }
    boolean isSkyGradient() { return skyGradient; }
    void setSkyGradient(boolean v) { skyGradient = v; store.setBool(KEY_SKY_GRADIENT, v); }
    boolean isRenderRainSnow() { return renderRainSnow; }
    void setRenderRainSnow(boolean v) { renderRainSnow = v; store.setBool(KEY_RENDER_RAIN_SNOW, v); }
    boolean isBiomeColors() { return biomeColors; }
    void setBiomeColors(boolean v) { biomeColors = v; store.setBool(KEY_BIOME_COLORS, v); }
    boolean isInstantSneak() { return instantSneak; }
    void setInstantSneak(boolean v) { instantSneak = v; store.setBool(KEY_INSTANT_SNEAK, v); }
    boolean isPreventPostShaders() { return preventPostShaders; }
    void setPreventPostShaders(boolean v) { preventPostShaders = v; store.setBool(KEY_PREVENT_POST_SHADERS, v); }

    void loadFromProps() {
        animWaterStill = store.loadBoolWithSysProp(KEY_ANIM_WATER_STILL, true);
        animWaterFlow = store.loadBoolWithSysProp(KEY_ANIM_WATER_FLOW, true);
        animLavaStill = store.loadBoolWithSysProp(KEY_ANIM_LAVA_STILL, true);
        animLavaFlow = store.loadBoolWithSysProp(KEY_ANIM_LAVA_FLOW, true);
        animFire = store.loadBoolWithSysProp(KEY_ANIM_FIRE, true);
        animPortal = store.loadBoolWithSysProp(KEY_ANIM_PORTAL, true);
        animSculk = store.loadBoolWithSysProp(KEY_ANIM_SCULK, true);
        animBlocksMaster = store.loadBoolWithSysProp(KEY_ANIM_BLOCKS_MASTER, true);
        particlesMaster = store.loadBoolWithSysProp(KEY_PARTICLES_MASTER, true);
        particleBlockBreak = store.loadBoolWithSysProp(KEY_PARTICLE_BLOCK_BREAK, true);
        particleBlockBreaking = store.loadBoolWithSysProp(KEY_PARTICLE_BLOCK_BREAKING, true);
        particleRainSplash = store.loadBoolWithSysProp(KEY_PARTICLE_RAIN_SPLASH, true);
        fogMaster = store.loadBoolWithSysProp(KEY_FOG_MASTER, true);
        fogOverworld = store.loadBoolWithSysProp(KEY_FOG_OVERWORLD, true);
        fogNether = store.loadBoolWithSysProp(KEY_FOG_NETHER, true);
        fogEnd = store.loadBoolWithSysProp(KEY_FOG_END, true);
        fogWater = store.loadBoolWithSysProp(KEY_FOG_WATER, true);
        fogLava = store.loadBoolWithSysProp(KEY_FOG_LAVA, true);
        fogPowderSnow = store.loadBoolWithSysProp(KEY_FOG_POWDER_SNOW, true);
        renderItemFrame = store.loadBoolWithSysProp(KEY_RENDER_ITEM_FRAME, true);
        renderArmorStand = store.loadBoolWithSysProp(KEY_RENDER_ARMOR_STAND, true);
        renderPainting = store.loadBoolWithSysProp(KEY_RENDER_PAINTING, true);
        renderPiston = store.loadBoolWithSysProp(KEY_RENDER_PISTON, true);
        renderBeaconBeam = store.loadBoolWithSysProp(KEY_RENDER_BEACON_BEAM, true);
        beaconBeamMaxHeight = store.loadIntWithSysProp(KEY_BEACON_BEAM_MAX_HEIGHT, 256, 32, 512);
        renderPlayerNameTag = store.loadBoolWithSysProp(KEY_RENDER_PLAYER_NAME_TAG, true);
        renderArmorStandNameTag = store.loadBoolWithSysProp(KEY_RENDER_ARMOR_STAND_NAME_TAG, true);
        renderItemFrameNameTag = store.loadBoolWithSysProp(KEY_RENDER_ITEM_FRAME_NAME_TAG, true);
        skySun = store.loadBoolWithSysProp(KEY_SKY_SUN, true);
        skyMoon = store.loadBoolWithSysProp(KEY_SKY_MOON, true);
        skyStars = store.loadBoolWithSysProp(KEY_SKY_STARS, true);
        skyGradient = store.loadBoolWithSysProp(KEY_SKY_GRADIENT, true);
        renderRainSnow = store.loadBoolWithSysProp(KEY_RENDER_RAIN_SNOW, true);
        biomeColors = store.loadBoolWithSysProp(KEY_BIOME_COLORS, true);
        instantSneak = store.loadBoolWithSysProp(KEY_INSTANT_SNEAK, false);
        preventPostShaders = store.loadBoolWithSysProp(KEY_PREVENT_POST_SHADERS, false);
    }

    void initDefaults() {
        store.putDefault(KEY_ANIM_WATER_STILL, animWaterStill);
        store.putDefault(KEY_ANIM_WATER_FLOW, animWaterFlow);
        store.putDefault(KEY_ANIM_LAVA_STILL, animLavaStill);
        store.putDefault(KEY_ANIM_LAVA_FLOW, animLavaFlow);
        store.putDefault(KEY_ANIM_FIRE, animFire);
        store.putDefault(KEY_ANIM_PORTAL, animPortal);
        store.putDefault(KEY_ANIM_SCULK, animSculk);
        store.putDefault(KEY_ANIM_BLOCKS_MASTER, animBlocksMaster);
        store.putDefault(KEY_PARTICLES_MASTER, particlesMaster);
        store.putDefault(KEY_PARTICLE_BLOCK_BREAK, particleBlockBreak);
        store.putDefault(KEY_PARTICLE_BLOCK_BREAKING, particleBlockBreaking);
        store.putDefault(KEY_PARTICLE_RAIN_SPLASH, particleRainSplash);
        store.putDefault(KEY_FOG_MASTER, fogMaster);
        store.putDefault(KEY_FOG_OVERWORLD, fogOverworld);
        store.putDefault(KEY_FOG_NETHER, fogNether);
        store.putDefault(KEY_FOG_END, fogEnd);
        store.putDefault(KEY_FOG_WATER, fogWater);
        store.putDefault(KEY_FOG_LAVA, fogLava);
        store.putDefault(KEY_FOG_POWDER_SNOW, fogPowderSnow);
        store.putDefault(KEY_RENDER_ITEM_FRAME, renderItemFrame);
        store.putDefault(KEY_RENDER_ARMOR_STAND, renderArmorStand);
        store.putDefault(KEY_RENDER_PAINTING, renderPainting);
        store.putDefault(KEY_RENDER_PISTON, renderPiston);
        store.putDefault(KEY_RENDER_BEACON_BEAM, renderBeaconBeam);
        store.putDefault(KEY_BEACON_BEAM_MAX_HEIGHT, beaconBeamMaxHeight);
        store.putDefault(KEY_RENDER_PLAYER_NAME_TAG, renderPlayerNameTag);
        store.putDefault(KEY_RENDER_ARMOR_STAND_NAME_TAG, renderArmorStandNameTag);
        store.putDefault(KEY_RENDER_ITEM_FRAME_NAME_TAG, renderItemFrameNameTag);
        store.putDefault(KEY_SKY_SUN, skySun);
        store.putDefault(KEY_SKY_MOON, skyMoon);
        store.putDefault(KEY_SKY_STARS, skyStars);
        store.putDefault(KEY_SKY_GRADIENT, skyGradient);
        store.putDefault(KEY_RENDER_RAIN_SNOW, renderRainSnow);
        store.putDefault(KEY_BIOME_COLORS, biomeColors);
        store.putDefault(KEY_INSTANT_SNEAK, instantSneak);
        store.putDefault(KEY_PREVENT_POST_SHADERS, preventPostShaders);
    }

    void applySysPropOverrides() {
        animWaterStill = Dx12ConfigStore.loadBoolSysPropOverride(KEY_ANIM_WATER_STILL, animWaterStill);
        animWaterFlow = Dx12ConfigStore.loadBoolSysPropOverride(KEY_ANIM_WATER_FLOW, animWaterFlow);
        animLavaStill = Dx12ConfigStore.loadBoolSysPropOverride(KEY_ANIM_LAVA_STILL, animLavaStill);
        animLavaFlow = Dx12ConfigStore.loadBoolSysPropOverride(KEY_ANIM_LAVA_FLOW, animLavaFlow);
        animFire = Dx12ConfigStore.loadBoolSysPropOverride(KEY_ANIM_FIRE, animFire);
        animPortal = Dx12ConfigStore.loadBoolSysPropOverride(KEY_ANIM_PORTAL, animPortal);
        animSculk = Dx12ConfigStore.loadBoolSysPropOverride(KEY_ANIM_SCULK, animSculk);
        animBlocksMaster = Dx12ConfigStore.loadBoolSysPropOverride(KEY_ANIM_BLOCKS_MASTER, animBlocksMaster);
        particlesMaster = Dx12ConfigStore.loadBoolSysPropOverride(KEY_PARTICLES_MASTER, particlesMaster);
        particleBlockBreak = Dx12ConfigStore.loadBoolSysPropOverride(KEY_PARTICLE_BLOCK_BREAK, particleBlockBreak);
        particleBlockBreaking = Dx12ConfigStore.loadBoolSysPropOverride(KEY_PARTICLE_BLOCK_BREAKING, particleBlockBreaking);
        particleRainSplash = Dx12ConfigStore.loadBoolSysPropOverride(KEY_PARTICLE_RAIN_SPLASH, particleRainSplash);
        fogMaster = Dx12ConfigStore.loadBoolSysPropOverride(KEY_FOG_MASTER, fogMaster);
        fogOverworld = Dx12ConfigStore.loadBoolSysPropOverride(KEY_FOG_OVERWORLD, fogOverworld);
        fogNether = Dx12ConfigStore.loadBoolSysPropOverride(KEY_FOG_NETHER, fogNether);
        fogEnd = Dx12ConfigStore.loadBoolSysPropOverride(KEY_FOG_END, fogEnd);
        fogWater = Dx12ConfigStore.loadBoolSysPropOverride(KEY_FOG_WATER, fogWater);
        fogLava = Dx12ConfigStore.loadBoolSysPropOverride(KEY_FOG_LAVA, fogLava);
        fogPowderSnow = Dx12ConfigStore.loadBoolSysPropOverride(KEY_FOG_POWDER_SNOW, fogPowderSnow);
        renderItemFrame = Dx12ConfigStore.loadBoolSysPropOverride(KEY_RENDER_ITEM_FRAME, renderItemFrame);
        renderArmorStand = Dx12ConfigStore.loadBoolSysPropOverride(KEY_RENDER_ARMOR_STAND, renderArmorStand);
        renderPainting = Dx12ConfigStore.loadBoolSysPropOverride(KEY_RENDER_PAINTING, renderPainting);
        renderPiston = Dx12ConfigStore.loadBoolSysPropOverride(KEY_RENDER_PISTON, renderPiston);
        renderBeaconBeam = Dx12ConfigStore.loadBoolSysPropOverride(KEY_RENDER_BEACON_BEAM, renderBeaconBeam);
        beaconBeamMaxHeight = Dx12ConfigStore.loadIntSysPropOverride(KEY_BEACON_BEAM_MAX_HEIGHT, beaconBeamMaxHeight, 32, 512);
        renderPlayerNameTag = Dx12ConfigStore.loadBoolSysPropOverride(KEY_RENDER_PLAYER_NAME_TAG, renderPlayerNameTag);
        renderArmorStandNameTag = Dx12ConfigStore.loadBoolSysPropOverride(KEY_RENDER_ARMOR_STAND_NAME_TAG, renderArmorStandNameTag);
        renderItemFrameNameTag = Dx12ConfigStore.loadBoolSysPropOverride(KEY_RENDER_ITEM_FRAME_NAME_TAG, renderItemFrameNameTag);
        skySun = Dx12ConfigStore.loadBoolSysPropOverride(KEY_SKY_SUN, skySun);
        skyMoon = Dx12ConfigStore.loadBoolSysPropOverride(KEY_SKY_MOON, skyMoon);
        skyStars = Dx12ConfigStore.loadBoolSysPropOverride(KEY_SKY_STARS, skyStars);
        skyGradient = Dx12ConfigStore.loadBoolSysPropOverride(KEY_SKY_GRADIENT, skyGradient);
        renderRainSnow = Dx12ConfigStore.loadBoolSysPropOverride(KEY_RENDER_RAIN_SNOW, renderRainSnow);
        biomeColors = Dx12ConfigStore.loadBoolSysPropOverride(KEY_BIOME_COLORS, biomeColors);
        instantSneak = Dx12ConfigStore.loadBoolSysPropOverride(KEY_INSTANT_SNEAK, instantSneak);
        preventPostShaders = Dx12ConfigStore.loadBoolSysPropOverride(KEY_PREVENT_POST_SHADERS, preventPostShaders);
    }
}
