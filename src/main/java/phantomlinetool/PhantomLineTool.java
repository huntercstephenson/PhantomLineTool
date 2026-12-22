package phantomlinetool;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.event.player.AttackBlockCallback;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.network.chat.Component;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.phys.Vec3;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;

public class PhantomLineTool implements ClientModInitializer {
	public static final String MOD_ID = "phantom-line-tool";
	public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

	private static final double PREVIEW_RANGE = 48.0;
	private static final int MAX_LENGTH = 64;
	private static final int PARTICLE_EVERY_TICKS = 4;
	// Max gap between clicks to count as a rapid triple-click (20 ticks = 1 second)
	private static final int CLICK_WINDOW_TICKS = 5;

	private static int tick = 0;
	private static int lastPressTick = -1000;
	private static int pressCount = 0;
	private static boolean wasDown = false;
	private static BlockPos firstPlaced = null;

	private static boolean previewing = false;
	private static BlockPos anchor = null;
	private static List<BlockPos> confirmedLine = null;

	@Override
	public void onInitializeClient() {
		UseBlockCallback.EVENT.register((player, level, hand, hit) -> {
			Minecraft mc = Minecraft.getInstance();
			if (player != mc.player || hand != InteractionHand.MAIN_HAND) {
				return InteractionResult.PASS;
			}
			if (!(player.getItemInHand(hand).getItem() instanceof BlockItem)) {
				return InteractionResult.PASS;
			}
			// A new press, not the game repeating because you're holding the button
			boolean newPress = !wasDown;

			if (previewing) {
				if (newPress) {
					confirm(mc);
				}
				return InteractionResult.FAIL;
			}
			if (!newPress) {
				return InteractionResult.PASS;
			}

			if (tick - lastPressTick <= CLICK_WINDOW_TICKS) {
				pressCount++;
			} else {
				pressCount = 1;
			}
			lastPressTick = tick;

			if (pressCount == 1) {
				// Remember where this click puts a block: it becomes the start of the line
				firstPlaced = hit.getBlockPos().relative(hit.getDirection());
				return InteractionResult.PASS;
			}
			if (pressCount == 2) {
				return InteractionResult.FAIL;
			}
			// Third rapid click
			pressCount = 0;
			startPreview(mc);
			return InteractionResult.FAIL;
		});

		// While previewing, a left-click cancels and must not break the block under the crosshair
		AttackBlockCallback.EVENT.register((player, level, hand, pos, direction) ->
				previewing ? InteractionResult.FAIL : InteractionResult.PASS);

		ClientTickEvents.END_CLIENT_TICK.register(PhantomLineTool::onTick);
		LOGGER.info("Phantom Line Tool loaded");
	}

	private static void onTick(Minecraft mc) {
		tick++;
		if (mc.player == null || mc.level == null) {
			previewing = false;
			anchor = null;
			wasDown = false;
			return;
		}
		if (previewing) {
			boolean holdingBlock = mc.player.getMainHandItem().getItem() instanceof BlockItem;
			if (mc.options.keyAttack.isDown() || !holdingBlock) {
				previewing = false;
				anchor = null;
				say(mc, "Line cancelled");
			} else if (tick % PARTICLE_EVERY_TICKS == 0) {
				drawPreview(mc);
			}
		}
		wasDown = mc.options.keyUse.isDown();
	}

	private static void startPreview(Minecraft mc) {
		if (firstPlaced == null || mc.level.getBlockState(firstPlaced).isAir()) {
			return; // the first click didn't place anything, so there's no start point
		}
		anchor = firstPlaced;
		previewing = true;
		say(mc, "Aim, then right-click to confirm or left-click to cancel");
	}

	private static void confirm(Minecraft mc) {
		BlockPos end = aimedSpot(mc);
		if (end == null || anchor == null) {
			say(mc, "Aim at something first");
			return;
		}
		confirmedLine = line(anchor, end);
		previewing = false;
		anchor = null;
		int toPlace = confirmedLine.size() - 1;
		say(mc, "Line confirmed: " + toPlace + " blocks (placing comes next version)");
		LOGGER.info("Phantom Line Tool: confirmed a line of {} blocks", toPlace);
	}

	private static void drawPreview(Minecraft mc) {
		BlockPos end = aimedSpot(mc);
		if (end == null || anchor == null) {
			return;
		}
		List<BlockPos> cells = line(anchor, end);
		for (int i = 0; i < cells.size(); i++) {
			BlockPos p = cells.get(i);
			boolean isEnd = i == 0 || i == cells.size() - 1;
			mc.level.addParticle(isEnd ? ParticleTypes.HAPPY_VILLAGER : ParticleTypes.END_ROD,
					p.getX() + 0.5, p.getY() + 0.5, p.getZ() + 0.5, 0.0, 0.0, 0.0);
		}
	}

	private static void say(Minecraft mc, String text) {
		if (mc.player != null) {
			mc.player.displayClientMessage(Component.literal(text), true);
		}
	}

	// The empty space just in front of whatever you're aiming at (where a block would be placed)
	private static BlockPos aimedSpot(Minecraft mc) {
		Vec3 eye = mc.player.getEyePosition();
		Vec3 look = mc.player.getLookAngle();
		BlockPos last = null;
		for (double d = 0.0; d <= PREVIEW_RANGE; d += 0.05) {
			int x = (int) Math.floor(eye.x + look.x * d);
			int y = (int) Math.floor(eye.y + look.y * d);
			int z = (int) Math.floor(eye.z + look.z * d);
			BlockPos p = new BlockPos(x, y, z);
			if (!mc.level.getBlockState(p).isAir()) {
				return last;
			}
			last = p;
		}
		// Aiming at open sky: use a point a short way ahead
		return new BlockPos(
				(int) Math.floor(eye.x + look.x * 10.0),
				(int) Math.floor(eye.y + look.y * 10.0),
				(int) Math.floor(eye.z + look.z * 10.0));
	}

	// A thin, one-block-wide line (3D Bresenham). Diagonal steps may touch at edges or corners.
	private static List<BlockPos> line(BlockPos from, BlockPos to) {
		List<BlockPos> out = new ArrayList<>();
		int x1 = from.getX(), y1 = from.getY(), z1 = from.getZ();
		int x2 = to.getX(), y2 = to.getY(), z2 = to.getZ();
		int dx = Math.abs(x2 - x1), dy = Math.abs(y2 - y1), dz = Math.abs(z2 - z1);
		int xs = x2 > x1 ? 1 : -1;
		int ys = y2 > y1 ? 1 : -1;
		int zs = z2 > z1 ? 1 : -1;

		out.add(new BlockPos(x1, y1, z1));

		if (dx >= dy && dx >= dz) {
			int p1 = 2 * dy - dx;
			int p2 = 2 * dz - dx;
			while (x1 != x2 && out.size() <= MAX_LENGTH) {
				x1 += xs;
				if (p1 >= 0) {
					y1 += ys;
					p1 -= 2 * dx;
				}
				if (p2 >= 0) {
					z1 += zs;
					p2 -= 2 * dx;
				}
				p1 += 2 * dy;
				p2 += 2 * dz;
				out.add(new BlockPos(x1, y1, z1));
			}
		} else if (dy >= dx && dy >= dz) {
			int p1 = 2 * dx - dy;
			int p2 = 2 * dz - dy;
			while (y1 != y2 && out.size() <= MAX_LENGTH) {
				y1 += ys;
				if (p1 >= 0) {
					x1 += xs;
					p1 -= 2 * dy;
				}
				if (p2 >= 0) {
					z1 += zs;
					p2 -= 2 * dy;
				}
				p1 += 2 * dx;
				p2 += 2 * dz;
				out.add(new BlockPos(x1, y1, z1));
			}
		} else {
			int p1 = 2 * dy - dz;
			int p2 = 2 * dx - dz;
			while (z1 != z2 && out.size() <= MAX_LENGTH) {
				z1 += zs;
				if (p1 >= 0) {
					y1 += ys;
					p1 -= 2 * dz;
				}
				if (p2 >= 0) {
					x1 += xs;
					p2 -= 2 * dz;
				}
				p1 += 2 * dy;
				p2 += 2 * dx;
				out.add(new BlockPos(x1, y1, z1));
			}
		}
		return out;
	}
}
