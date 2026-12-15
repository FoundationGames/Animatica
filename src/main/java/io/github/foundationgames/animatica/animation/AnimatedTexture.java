package io.github.foundationgames.animatica.animation;

import com.google.common.collect.ImmutableList;
import com.mojang.blaze3d.platform.NativeImage;
import io.github.foundationgames.animatica.Animatica;
import io.github.foundationgames.animatica.util.TextureUtil;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Supplier;
import net.minecraft.client.Minecraft;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.textures.AddressMode;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import net.minecraft.client.renderer.texture.ExternalTextureProvider;
import net.minecraft.client.renderer.texture.TextureContents;
import net.minecraft.client.renderer.texture.TextureHandle;
import net.minecraft.client.renderer.texture.TextureResources;
import java.nio.file.Path;
import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.resources.ResourceManager;
import io.github.foundationgames.animatica.util.Utilities;

/**
 * A copy of a texture with OptiFine/MCPatcher animations drawn over it. 26.4 removed DynamicTexture
 * and Tickable, so this owns its GPU texture directly, is handed to the TextureManager through an
 * {@link ExternalTextureProvider}, and is ticked by {@link AnimationLoader}.
 */
public class AnimatedTexture implements TextureHandle, AutoCloseable {
    // Daemon threads, so an idle pool never keeps the game process alive after the client exits.
    public static final ExecutorService EXECUTORS = Executors.newFixedThreadPool(4,
            Thread.ofPlatform().name("Animatica-Frame-", 0).daemon(true).factory());

    public final Animation[] anims;
    private final NativeImage original;
    private final NativeImage pixels;
    private final TextureResources gpu;
    private int frame = 0;
    private boolean closed = false;
    // A frame changed while the previous one was still being drawn or uploaded, so draw again once it is done.
    private boolean redrawPending = false;

    private CompletableFuture<Void> frameWaitingOn = null;
    private CompletableFuture<Void> frameDrawing = null;

    private record DrawStep(Animation anim, Phase phase, int phaseFrame) {}

    public static Optional<AnimatedTexture> tryCreate(ResourceManager resources, Identifier targetTexId, List<AnimationMeta> anims) {
        try (var contents = TextureContents.load(resources, targetTexId)) {
            return Optional.of(new AnimatedTexture(targetTexId::toString, resources, anims, contents));
        } catch (IOException e) { Animatica.LOG.error(e); }

        return Optional.empty();
    }

    public AnimatedTexture(Supplier<String> name, ResourceManager resources, List<AnimationMeta> metas, TextureContents contents) throws IOException {
        NativeImage image = contents.image();
        this.anims = new Animation[metas.size()];
        for (int i = 0; i < metas.size(); i++) {
            this.anims[i] = new Animation(metas.get(i), resources);
        }
        this.original = new NativeImage(image.getWidth(), image.getHeight(), false);
        this.original.copyFrom(image);
        this.pixels = new NativeImage(image.getWidth(), image.getHeight(), false);

        // Keep the target texture's own blur and clamp settings from its .png.mcmeta.
        AddressMode address = contents.clamp() ? AddressMode.CLAMP_TO_EDGE : AddressMode.REPEAT;
        FilterMode filter = contents.blur() ? FilterMode.LINEAR : FilterMode.NEAREST;
        GpuSampler sampler = RenderSystem.getSamplerCache().getSampler(address, address, filter, filter, false);

        updateAndDraw(this.pixels, true, Runnable::run);
        this.gpu = TextureResources.from2dImage(name, this.pixels, sampler);
    }

    @Override
    public GpuTextureView textureView() {
        return this.gpu.textureView();
    }

    @Override
    public GpuSampler sampler() {
        return this.gpu.sampler();
    }

    public void dumpContents(Identifier id, Path dir) {
        this.gpu.dumpContents(id, dir);
    }

    private void upload() {
        if (!this.closed) {
            this.pixels.writeToGpuTexture(RenderSystem.getDevice().createCommandEncoder(), this.gpu.texture());
        }
    }

    public boolean canLoop() {
        for (var anim : anims) {
            if (!anim.isOnFrameZero()) {
                return false;
            }
        }
        // All animations for this texture are at zero again, so the frame counter can be reset
        return true;
    }

    private @Nullable CompletableFuture<Void> getFrameWaitingOn() {
        if (this.frameWaitingOn != null && this.frameWaitingOn.isDone()) {
            this.frameWaitingOn = null;
        }

        return this.frameWaitingOn;
    }

    public void updateAndDraw(NativeImage image, boolean force, Executor exec) {
        boolean changed = false;

        if (canLoop()) {
            if (frame > 0) {
                frame = 0;
            }
        } else if (frame <= 0) {
            changed = true;
        }

        for (var anim : anims) {
            if (anim.isChanged()) {
                changed = true;
                break;
            }
        }

        if (changed || force || this.redrawPending) {
            // Wait for the previous frame, but remember the change: a phase that stays the same for a while
            // would otherwise never be drawn.
            if (this.getFrameWaitingOn() != null) {
                this.redrawPending = true;
            } else {
                this.redrawPending = false;
                // Read each animation's phase now. The animations advance below, before a worker
                // thread gets to draw this frame.
                List<DrawStep> steps = new ArrayList<>(anims.length);
                for (var anim : anims) {
                    steps.add(new DrawStep(anim, anim.getCurrentPhase(), anim.getPhaseFrame()));
                }
                Runnable draw = () -> {
                    image.copyFrom(this.original);

                    for (var step : steps) {
                        var anim = step.anim();
                        if (step.phase() instanceof InterpolatedPhase iPhase) {
                            TextureUtil.blendCopy(anim.sourceTexture, 0, iPhase.prevV, 0, iPhase.v, anim.width, anim.height, image, anim.targetX, anim.targetY, iPhase.blend.getBlend(step.phaseFrame()));
                        } else {
                            TextureUtil.copy(anim.sourceTexture, 0, step.phase().v, anim.width, anim.height, image, anim.targetX, anim.targetY);
                        }
                    }
                };
                if (force) {
                    // The first frame is drawn before the GPU texture exists.
                    draw.run();
                } else {
                    // The next frame waits for the upload, not just the draw, so it never writes into
                    // the pixel buffer while the previous frame is still waiting to be uploaded.
                    this.frameDrawing = CompletableFuture.runAsync(draw, exec);
                    this.frameWaitingOn = this.frameDrawing.thenRunAsync(this::upload, Minecraft.getInstance());
                }
            }
        }

        for (var anim : anims) {
            anim.advance();
        }
        frame++;
    }

    public void tick() {
        if (!this.closed) {
            this.updateAndDraw(this.pixels, false, EXECUTORS);
        }
    }

    @Override
    public void close() {
        if (this.closed) return;
        this.closed = true;
        // A frame may still be drawing into the buffers on a worker thread. Only wait for the draw: the
        // upload runs on this thread later and does nothing once the texture is closed.
        var pending = this.frameDrawing;
        if (pending != null) {
            try { pending.join(); } catch (RuntimeException ignored) { }
        }
        for (var anim : anims) {
            anim.close();
        }

        this.original.close();
        this.pixels.close();
        this.gpu.close();
    }

    // Represents an active animation from an animation meta file; progresses through phases while being drawn
    public static class Animation implements AutoCloseable {
        private final List<Phase> phases;
        public final NativeImage sourceTexture;
        public final int targetX;
        public final int targetY;
        public final int width;
        public final int height;
        private final int duration;

        private int frame = 0;
        private Phase currentPhase = null;
        private int phaseFrame = 0;
        private boolean changed = true;

        // Assembles all animation phases for one texture animation being baked
        public Animation(AnimationMeta meta, ResourceManager resources) throws IOException {
            this.targetX = meta.targetX();
            this.targetY = meta.targetY();
            this.width = meta.width();
            this.height = meta.height();

            try (var source = resources.getResourceOrThrow(meta.source()).open()) {
                this.sourceTexture = NativeImage.read(source);
            }

            var phases = ImmutableList.<Phase>builder();
            int duration = 0;

            final int textureFrameCount = (int)Math.floor((float) sourceTexture.getHeight() / meta.height());
            final int animFrameCount = Math.max(textureFrameCount, meta.getGreatestUsedFrame() + 1);

            // The int array stored for each frame must contain the frame mapping and duration
            List<int[]> frames = new ArrayList<>();
            for (int f = 0; f < animFrameCount; f++) {
                if (f >= textureFrameCount && !meta.frameMapping().containsKey(f)) {
                    continue;
                }

                frames.add(new int[] {
                        meta.frameMapping().getOrDefault(f, f),
                        meta.frameDurations().getOrDefault(f, meta.defaultFrameDuration())
                });
            }

            for (int i = 0; i < frames.size(); i++) {
                int[] frame = frames.get(i);

                int fMap = frame[0];
                int fDuration = frame[1];

                int v = getVForFrame(fMap, textureFrameCount);
                int nextV = getVForFrame(frames.get(Math.floorMod(i + 1, frames.size()))[0], textureFrameCount);

                if (meta.interpolate()) {
                    if (meta.interpolationDelay() > 0) {
                        // Adds a static version of the current phase as a "delay" before the next interpolated phase (if specified in animation)
                        phases.add(new Phase(meta.interpolationDelay(), v));
                        duration += meta.interpolationDelay();
                    }

                    // Add interpolated animation phase
                    final int interpolatedDuration = fDuration - meta.interpolationDelay();
                    phases.add(new InterpolatedPhase(interpolatedDuration, v, nextV, (phaseFrame) -> ((float) phaseFrame / interpolatedDuration)));
                    duration += interpolatedDuration;
                } else {
                    phases.add(new Phase(fDuration, v));
                    duration += fDuration;
                }
            }

            this.duration = duration;
            this.phases = phases.build();

            updateCurrentPhase();
        }

        public void updateCurrentPhase() {
            changed = false;
            int progress = frame;

            for (var phase : phases) {
                progress -= phase.duration; // Take away as much progress as each phase is long, until progress is below zero
                if (progress < 0) {
                    if (currentPhase != phase) {
                        // Marks baking anim as changed should it be in a new, unique phase
                        changed = true;
                    }
                    if (phase instanceof InterpolatedPhase iPhase) changed = iPhase.hasChangingV(); // Marks baking anim as changed should its current phase be changing

                    this.currentPhase = phase;
                    this.phaseFrame = phase.duration + progress; // Adding progress to the phase duration results in how far it is into the phase

                    return;
                }
            }
        }

        public Phase getCurrentPhase() {
            return currentPhase;
        }

        public int getPhaseFrame() {
            return phaseFrame;
        }

        public boolean isOnFrameZero() {
            return frame <= 0;
        }

        public boolean isChanged() {
            return changed;
        }

        public void advance() {
            frame++;
            if (frame >= duration) {
                frame = 0;
            }
            updateCurrentPhase();
        }

        @Override
        public void close() {
            this.sourceTexture.close();
        }

        private int getVForFrame(int frame, int textureFrameCount) {
            return Utilities.clamp(frame * this.height, 0, (textureFrameCount - 1) * this.height);
        }
    }

    // Represents a phase that an animation is in (loosely defined by the animation file's "tile"s)
    // Base class represents the simplest possible type of animation phase, which only needs to generate
    // one texture to be used over a period of time
    public static class Phase {
        public final int duration;
        public final int v;

        public Phase(int duration, int v) {
            this.duration = duration;
            this.v = v;
        }

        @Override
        public String toString() {
            return "Animation Bakery Phase { v: "+this.v+" }";
        }
    }

    // A phase that blends between its previous phase and itself, requiring the generation of many
    // more textures to construct the blend animation
    public static class InterpolatedPhase extends Phase {
        public final int prevV;
        public final BlendInterpolator blend;

        public InterpolatedPhase(int duration, int v1, int v2, BlendInterpolator blend) {
            super(duration, v2);
            this.prevV = v1;
            this.blend = blend;
        }

        public boolean hasChangingV() {
            return this.prevV != this.v;
        }
    }

    @FunctionalInterface
    public interface BlendInterpolator {
        float getBlend(int phaseFrame);
    }
}
