package io.github.foundationgames.animatica.test;

import io.github.foundationgames.animatica.Animatica;
import io.github.foundationgames.animatica.animation.AnimatedTexture;
import io.github.foundationgames.animatica.animation.AnimationLoader;
import com.mojang.blaze3d.platform.NativeImage;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.events.ContainerEventHandler;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.screens.inventory.InventoryScreen;
import net.minecraft.client.gui.screens.options.VideoSettingsScreen;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;

/**
 * The gametest mod ships two OptiFine-style animations for the inventory background
 * (see src/gametest/resources/assets/minecraft/optifine/anim). This opens the inventory and
 * samples the animated areas across several screenshots.
 */
public class AnimaticaClientTest implements FabricClientGameTest {
	private static final Identifier INVENTORY = Identifier.withDefaultNamespace("textures/gui/container/inventory.png");

	@Override
	public void runTest(ClientGameTestContext context) {
		boolean registered = context.computeOnClient(mc -> AnimationLoader.INSTANCE.getAnimationId(INVENTORY) != null);
		System.out.println("[animatica-test] animated textures: " + context.computeOnClient(mc -> AnimationLoader.INSTANCE.textures().keySet()));
		check(registered, "the inventory background has an animated copy");

		try (TestSingleplayerContext sp = context.worldBuilder().create()) {
			sp.getConnection().waitForChunksRender();
			context.setScreen(() -> new InventoryScreen(context.computeOnClient(mc -> mc.player)));
			context.waitForScreen(InventoryScreen.class);
			context.waitTicks(2);

			Set<String> swapColors = new HashSet<>();
			int minFade = 255, maxFade = 0;
			boolean sawMidFade = false;
			for (int i = 0; i < 8; i++) {
				Path shot = context.takeScreenshot("animatica-inventory-" + i);
				int swap = sample(context, shot, 16, 16);
				int fade = sample(context, shot, 152, 8);
				swapColors.add(Integer.toHexString(swap & 0xFFFFFF));
				int grey = fade & 0xFF;
				minFade = Math.min(minFade, grey);
				maxFade = Math.max(maxFade, grey);
				if (grey > 40 && grey < 215) sawMidFade = true;
				System.out.println("[animatica-test] frame " + i + ": swap #" + Integer.toHexString(swap & 0xFFFFFF) + ", fade #" + Integer.toHexString(fade & 0xFFFFFF));
				context.waitTicks(7);
			}
			check(swapColors.contains("ff0000") && swapColors.contains("ff"), "the swap area shows both red and blue (saw " + swapColors + ")");
			check(maxFade - minFade > 100, "the fade area changes brightness (" + minFade + " to " + maxFade + ")");
			check(sawMidFade, "the interpolated fade shows an in-between grey");

			// With the video setting off, the vanilla texture is used again.
			context.runOnClient(mc -> Animatica.CONFIG.animatedTextures = false);
			context.waitTicks(2);
			Path off = context.takeScreenshot("animatica-inventory-disabled");
			int vanilla = sample(context, off, 16, 16) & 0xFFFFFF;
			System.out.println("[animatica-test] disabled: #" + Integer.toHexString(vanilla));
			check(vanilla != 0xFF0000 && vanilla != 0x0000FF, "turning animated textures off shows the vanilla background");
			context.runOnClient(mc -> Animatica.CONFIG.animatedTextures = true);
			context.setScreen(() -> null);

			// The texture animation toggle is added once, to the quality group of the video settings.
			context.setScreen(() -> context.computeOnClient(mc -> new VideoSettingsScreen(null, mc, mc.options)));
			context.waitForScreen(VideoSettingsScreen.class);
			context.waitTicks(2);
			String label = Component.translatable("option.animatica.animated_textures").getString();
			long toggles = context.computeOnClient(mc -> countWidgets(mc.gui.screen(), label));
			context.takeScreenshot("animatica-video-settings");
			System.out.println("[animatica-test] texture animation toggles on the video screen: " + toggles);
			check(toggles == 1, "the video settings show exactly one texture animation toggle");
			context.setScreen(() -> null);

			checkPhaseChangeWhileDrawing(context);
		}
	}

	/**
	 * A phase change that happens while the previous frame is still being drawn must still be drawn once that
	 * frame is done. The crafting table animation only swaps between two static phases, so nothing else forces
	 * a redraw. The previous frame's draw is held back here until the phase has changed.
	 */
	private static void checkPhaseChangeWhileDrawing(ClientGameTestContext context) {
		Identifier target = Identifier.withDefaultNamespace("textures/gui/container/crafting_table.png");
		AnimatedTexture texture = context.computeOnClient(mc -> AnimationLoader.INSTANCE.textures().entrySet().stream()
			.filter(e -> e.getKey().getPath().contains("crafting_table")).map(java.util.Map.Entry::getValue).findFirst().orElse(null));
		check(texture != null && texture.anims.length == 1, "the crafting table has one swap animation");
		context.waitFor(mc -> !framePending(texture), 200);
		java.util.List<Runnable> held = new java.util.ArrayList<>();
		NativeImage pixels = field(texture, "pixels");
		boolean scheduled = context.computeOnClient(mc -> {
			AnimatedTexture.Animation anim = texture.anims[0];
			// Step to a phase change, holding back the draw it schedules.
			for (int i = 0; i < 40 && held.isEmpty(); i++)
				texture.updateAndDraw(pixels, false, held::add);
			if (held.isEmpty())
				return false;
			// Step into the next phase while that frame is still pending.
			AnimatedTexture.Phase drawn = anim.getCurrentPhase();
			for (int i = 0; i < 40 && anim.getCurrentPhase() == drawn; i++)
				texture.updateAndDraw(pixels, false, Runnable::run);
			// One more frame in the new phase clears its changed flag, so only a remembered redraw can show it.
			texture.updateAndDraw(pixels, false, Runnable::run);
			held.forEach(Runnable::run);
			return true;
		});
		check(scheduled, "a frame was scheduled at a phase change");
		context.waitTicks(3);
		context.waitFor(mc -> !framePending(texture), 200);
		boolean current = context.computeOnClient(mc -> {
			AnimatedTexture.Animation anim = texture.anims[0];
			int expected = anim.sourceTexture.getPixel(1, anim.getCurrentPhase().v + 1);
			int shown = pixels.getPixel(anim.targetX + 1, anim.targetY + 1);
			System.out.println("[animatica-test] after a held frame: shown #" + Integer.toHexString(shown) + ", current phase #" + Integer.toHexString(expected));
			return shown == expected;
		});
		check(current, "a phase change during a pending frame is drawn once that frame finishes");
	}

	private static boolean framePending(AnimatedTexture texture) {
		java.util.concurrent.CompletableFuture<?> future = field(texture, "frameWaitingOn");
		return future != null && !future.isDone();
	}

	@SuppressWarnings("unchecked")
	private static <T> T field(AnimatedTexture texture, String name) {
		try {
			java.lang.reflect.Field field = AnimatedTexture.class.getDeclaredField(name);
			field.setAccessible(true);
			return (T) field.get(texture);
		} catch (ReflectiveOperationException e) {
			throw new IllegalStateException(e);
		}
	}

	/** Counts widgets under {@code parent}, at any depth, whose label starts with {@code label}. */
	private static long countWidgets(GuiEventListener parent, String label) {
		long count = parent instanceof AbstractWidget widget && widget.getMessage().getString().startsWith(label) ? 1 : 0;
		if (parent instanceof ContainerEventHandler container) {
			for (GuiEventListener child : container.children())
				count += countWidgets(child, label);
		}
		return count;
	}

	/** Reads the window pixel at texture coordinates (u, v) of the inventory panel. */
	private static int sample(ClientGameTestContext context, Path screenshot, int u, int v) {
		int[] pos = context.computeOnClient(mc -> {
			int scale = (int) mc.getWindow().getGuiScale();
			int left = (mc.getWindow().getGuiScaledWidth() - 176) / 2;
			int top = (mc.getWindow().getGuiScaledHeight() - 166) / 2;
			return new int[] {(left + u) * scale + scale / 2, (top + v) * scale + scale / 2};
		});
		try {
			BufferedImage image = ImageIO.read(screenshot.toFile());
			return image.getRGB(pos[0], pos[1]);
		} catch (IOException e) {
			throw new RuntimeException(e);
		}
	}

	private static void check(boolean ok, String what) {
		if (!ok)
			throw new AssertionError("Failed: " + what);
		System.out.println("[animatica-test] ok: " + what);
	}
}
