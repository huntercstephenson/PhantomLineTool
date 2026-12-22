package phantomlinetool;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.event.player.AttackBlockCallback;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.network.chat.Component;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.Half;
import net.minecraft.world.level.block.state.properties.SlabType;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

public class PhantomLineTool implements ClientModInitializer {
	public static final String MOD_ID = "phantom-line-tool";
	public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

	private static final double REACH = 4.5;
	private static final double PREVIEW_RANGE = 64.0;
	private static final int MAX_LENGTH = 128;
	private static final int PARTICLE_EVERY_TICKS = 4;
	// Max gap between clicks to count as a rapid triple-click (20 ticks = 1 second)
	private static final int CLICK_WINDOW_TICKS = 5;
	// Ticks between placed blocks (lower = faster)
	private static final int PLACE_EVERY_TICKS = 2;
	// Give up if nothing was placed for this long while waiting for you to walk closer
	private static final int STALL_TICKS = 200;
	private static final int MAX_ATTEMPTS = 4;

	private static final int IDLE = 0;
	private static final int PREVIEW = 1;
	private static final int PLACING = 2;

	private record Click(BlockHitResult hit, boolean supported) {
	}

	private static int state = IDLE;
	private static int tick = 0;
	private static int lastPressTick = -1000;
	private static int pressCount = 0;
	private static boolean wasDown = false;
	private static boolean skipNextPress = false;
	private static boolean injecting = false;

	private static BlockPos firstPlaced = null;
	private static BlockPos anchor = null;
	private static boolean anchorTop = false;

	private static final List<BlockPos> pending = new ArrayList<>();
	private static final Map<BlockPos, Integer> attempts = new HashMap<>();
	private static int placed = 0;
	private static int skipped = 0;
	private static int cooldown = 0;
	private static int lastProgressTick = 0;

	@Override
	public void onInitializeClient() {
		UseBlockCallback.EVENT.register((player, level, hand, hit) -> {
			Minecraft mc = Minecraft.getInstance();
			if (injecting || player != mc.player) {
				return InteractionResult.PASS;
			}
			// While a line is being previewed or placed, swallow every normal placement
			if (state != IDLE) {
				return InteractionResult.FAIL;
			}
			if (hand != InteractionHand.MAIN_HAND
					|| !(player.getItemInHand(hand).getItem() instanceof BlockItem)) {
				return InteractionResult.PASS;
			}
			// A new press, not the game repeating because you're holding the button
			boolean newPress = !wasDown;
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
				// This click places the start block of the line
				firstPlaced = hit.getBlockPos().relative(hit.getDirection());
				return InteractionResult.PASS;
			}
			if (pressCount == 2) {
				return InteractionResult.FAIL;
			}
			pressCount = 0;
			startPreview(mc);
			return InteractionResult.FAIL;
		});

		// Left-click cancels, so it must not also break the block under the crosshair
		AttackBlockCallback.EVENT.register((player, level, hand, pos, direction) ->
				state != IDLE ? InteractionResult.FAIL : InteractionResult.PASS);

		ClientTickEvents.END_CLIENT_TICK.register(PhantomLineTool::onTick);
		LOGGER.info("Phantom Line Tool loaded");
	}

	// ================= Main loop =================

	private static void onTick(Minecraft mc) {
		tick++;
		if (mc.player == null || mc.level == null || mc.gameMode == null) {
			state = IDLE;
			anchor = null;
			pending.clear();
			wasDown = false;
			return;
		}
		boolean down = mc.options.keyUse.isDown();
		boolean pressed = down && !wasDown;
		wasDown = down;
		if (skipNextPress) {
			pressed = false;
			skipNextPress = false;
		}

		boolean holdingBlock = mc.player.getMainHandItem().getItem() instanceof BlockItem;

		if (state == PREVIEW) {
			if (mc.options.keyAttack.isDown() || !holdingBlock) {
				cancel(mc);
			} else if (pressed) {
				confirm(mc);
			} else if (tick % PARTICLE_EVERY_TICKS == 0) {
				drawPreview(mc);
			}
		} else if (state == PLACING) {
			if (mc.options.keyAttack.isDown()) {
				finish(mc, "Stopped");
			} else if (!holdingBlock) {
				finish(mc, "Out of blocks");
			} else {
				runPlacing(mc);
			}
		}
	}

	// ================= Preview =================

	private static void startPreview(Minecraft mc) {
		if (firstPlaced == null || mc.level.getBlockState(firstPlaced).isAir()) {
			return; // the first click didn't place anything, so there's no start point
		}
		anchor = firstPlaced;
		BlockState st = mc.level.getBlockState(anchor);
		anchorTop = false;
		if (st.hasProperty(BlockStateProperties.HALF)) {
			anchorTop = st.getValue(BlockStateProperties.HALF) == Half.TOP;
		} else if (st.hasProperty(BlockStateProperties.SLAB_TYPE)) {
			anchorTop = st.getValue(BlockStateProperties.SLAB_TYPE) == SlabType.TOP;
		}
		state = PREVIEW;
		skipNextPress = true; // the click that started the preview must not also confirm it
		say(mc, "Aim your line. Right-click: place. Left-click: cancel. Sneak: straight.", true);
	}

	private static void cancel(Minecraft mc) {
		state = IDLE;
		anchor = null;
		pending.clear();
		say(mc, "Line cancelled", true);
	}

	private static void drawPreview(Minecraft mc) {
		BlockPos end = targetEnd(mc);
		if (end == null) {
			return;
		}
		List<BlockPos> cells = line(anchor, end);
		int free = 0;
		int blocked = 0;
		for (int i = 0; i < cells.size(); i++) {
			BlockPos p = cells.get(i);
			boolean isEnd = i == 0 || i == cells.size() - 1;
			boolean freeCell = isFree(mc.level.getBlockState(p));
			if (i > 0) {
				if (freeCell) {
					free++;
				} else {
					blocked++;
				}
			}
			var type = isEnd ? ParticleTypes.HAPPY_VILLAGER
					: (freeCell ? ParticleTypes.END_ROD : ParticleTypes.SMOKE);
			mc.level.addParticle(type, p.getX() + 0.5, p.getY() + 0.5, p.getZ() + 0.5, 0.0, 0.0, 0.0);
		}
		if (tick % 20 == 0) {
			say(mc, "Line: " + free + " blocks" + (blocked > 0 ? " (" + blocked + " blocked)" : "")
					+ " - right-click to place, left-click to cancel", false);
		}
	}

	// ================= Placing =================

	private static void confirm(Minecraft mc) {
		BlockPos end = targetEnd(mc);
		if (end == null || anchor == null) {
			say(mc, "Aim at something first", true);
			return;
		}
		List<BlockPos> cells = line(anchor, end);
		pending.clear();
		attempts.clear();
		placed = 0;
		skipped = 0;
		for (int i = 1; i < cells.size(); i++) {
			BlockPos c = cells.get(i);
			if (isFree(mc.level.getBlockState(c))) {
				pending.add(c);
			} else {
				skipped++;
			}
		}
		if (pending.isEmpty()) {
			say(mc, "Nothing to place there", true);
			return;
		}
		state = PLACING;
		cooldown = 0;
		lastProgressTick = tick;
		say(mc, "Placing " + pending.size() + " blocks...", true);
	}

	private static void runPlacing(Minecraft mc) {
		if (pending.isEmpty()) {
			finish(mc, "Done");
			return;
		}
		if (cooldown > 0) {
			cooldown--;
			return;
		}
		boolean waiting = false; // some spot has support but is out of your reach
		Iterator<BlockPos> it = pending.iterator();
		while (it.hasNext()) {
			BlockPos cell = it.next();
			if (!isFree(mc.level.getBlockState(cell))) {
				it.remove();
				skipped++;
				continue;
			}
			Click click = findClick(mc, cell);
			if (click.hit() == null) {
				if (click.supported()) {
					waiting = true;
				}
				continue;
			}
			InteractionResult result;
			injecting = true;
			try {
				result = mc.gameMode.useItemOn(mc.player, InteractionHand.MAIN_HAND, click.hit());
			} finally {
				injecting = false;
			}
			if (result.consumesAction()) {
				it.remove();
				placed++;
				lastProgressTick = tick;
			} else {
				int n = attempts.merge(cell, 1, Integer::sum);
				if (n >= MAX_ATTEMPTS) {
					it.remove();
					skipped++;
				}
			}
			cooldown = PLACE_EVERY_TICKS;
			return;
		}

		// Nothing could be placed this tick
		if (pending.isEmpty()) {
			finish(mc, "Done");
			return;
		}
		if (waiting) {
			if (tick - lastProgressTick > STALL_TICKS) {
				finish(mc, "Stopped, the rest is out of reach");
			} else if (tick % 40 == 0) {
				say(mc, "Walk closer to finish the line (" + pending.size() + " left)", false);
			}
			return;
		}
		// Whatever is left has nothing next to it to click against
		skipped += pending.size();
		pending.clear();
		finish(mc, "Done");
	}

	private static void finish(Minecraft mc, String why) {
		state = IDLE;
		anchor = null;
		pending.clear();
		say(mc, why + ": placed " + placed + ", skipped " + skipped, true);
	}

	// Finds a neighboring solid block whose face we can click to put a block in this cell
	private static Click findClick(Minecraft mc, BlockPos cell) {
		Vec3 eye = mc.player.getEyePosition();
		Direction[] order = anchorTop
				? new Direction[] {Direction.UP, Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST, Direction.DOWN}
				: new Direction[] {Direction.DOWN, Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST, Direction.UP};
		boolean supported = false;
		for (Direction d : order) {
			BlockPos n = cell.relative(d);
			BlockState s = mc.level.getBlockState(n);
			if (s.isAir() || s.canBeReplaced() || mc.level.getBlockEntity(n) != null) {
				continue;
			}
			supported = true;
			Direction face = d.getOpposite();
			double hx = n.getX() + 0.5 + face.getStepX() * 0.5;
			double hy = n.getY() + 0.5 + face.getStepY() * 0.5;
			double hz = n.getZ() + 0.5 + face.getStepZ() * 0.5;
			if (face != Direction.UP && face != Direction.DOWN) {
				// stairs, slabs and trapdoors pick top or bottom half from how high you click
				hy = n.getY() + (anchorTop ? 0.75 : 0.25);
			}
			Vec3 hitPos = new Vec3(hx, hy, hz);
			if (eye.distanceToSqr(hitPos) <= REACH * REACH) {
				return new Click(new BlockHitResult(hitPos, face, n, false), true);
			}
		}
		return new Click(null, supported);
	}

	// ================= Helpers =================

	private static boolean isFree(BlockState s) {
		return s.isAir() || s.canBeReplaced();
	}

	private static void say(Minecraft mc, String text, boolean log) {
		if (log) {
			LOGGER.info("Phantom Line Tool: {}", text);
		}
		if (mc.player != null) {
			mc.player.sendOverlayMessage(Component.literal(text));
		}
	}

	// Where the line ends: the spot you're aiming at, snapped straight if you're sneaking
	private static BlockPos targetEnd(Minecraft mc) {
		BlockPos end = aimedSpot(mc);
		if (end == null || anchor == null) {
			return null;
		}
		return mc.options.keyShift.isDown() ? snapToAxis(anchor, end) : end;
	}

	private static BlockPos snapToAxis(BlockPos from, BlockPos to) {
		int ax = Math.abs(to.getX() - from.getX());
		int ay = Math.abs(to.getY() - from.getY());
		int az = Math.abs(to.getZ() - from.getZ());
		if (ax >= ay && ax >= az) {
			return new BlockPos(to.getX(), from.getY(), from.getZ());
		}
		if (ay >= ax && ay >= az) {
			return new BlockPos(from.getX(), to.getY(), from.getZ());
		}
		return new BlockPos(from.getX(), from.getY(), to.getZ());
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
			if (!isFree(mc.level.getBlockState(p))) {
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
