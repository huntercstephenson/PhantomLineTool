package phantomlinetool;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.world.phys.Vec3;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;

public class PhantomLineTool implements ClientModInitializer {
	public static final String MOD_ID = "phantom-line-tool";
	public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

	private static final double REACH = 6.0;
	private static final int MAX_LENGTH = 64;
	private static final int PARTICLE_EVERY_TICKS = 5;

	private static int tickCounter = 0;

	@Override
	public void onInitializeClient() {
		ClientTickEvents.END_CLIENT_TICK.register(PhantomLineTool::onTick);
		LOGGER.info("Phantom Line Tool loaded");
	}

	private static void onTick(Minecraft mc) {
		if (mc.player == null || mc.level == null) {
			return;
		}
		tickCounter++;
		if (tickCounter % PARTICLE_EVERY_TICKS != 0) {
			return;
		}

		BlockPos end = aimedSpot(mc);
		if (end == null) {
			return;
		}
		BlockPos start = mc.player.blockPosition();

		for (BlockPos p : line(start, end)) {
			mc.level.addParticle(ParticleTypes.END_ROD,
					p.getX() + 0.5, p.getY() + 0.5, p.getZ() + 0.5, 0.0, 0.0, 0.0);
		}
	}

	// The empty space just in front of whatever you're aiming at (where a block would be placed)
	private static BlockPos aimedSpot(Minecraft mc) {
		Vec3 eye = mc.player.getEyePosition();
		Vec3 look = mc.player.getLookAngle();
		BlockPos last = null;
		for (double d = 0.0; d <= REACH; d += 0.05) {
			int x = (int) Math.floor(eye.x + look.x * d);
			int y = (int) Math.floor(eye.y + look.y * d);
			int z = (int) Math.floor(eye.z + look.z * d);
			BlockPos p = new BlockPos(x, y, z);
			if (!mc.level.getBlockState(p).isAir()) {
				return last;
			}
			last = p;
		}
		return last;
	}

	// A line of blocks where each one touches the previous one face to face
	private static List<BlockPos> line(BlockPos from, BlockPos to) {
		List<BlockPos> out = new ArrayList<>();
		int[] d = {to.getX() - from.getX(), to.getY() - from.getY(), to.getZ() - from.getZ()};
		int[] moved = {0, 0, 0};
		int[] pos = {from.getX(), from.getY(), from.getZ()};
		int total = Math.abs(d[0]) + Math.abs(d[1]) + Math.abs(d[2]);
		total = Math.min(total, MAX_LENGTH);

		out.add(from);
		for (int i = 0; i < total; i++) {
			int axis = -1;
			double best = Double.MAX_VALUE;
			for (int k = 0; k < 3; k++) {
				int len = Math.abs(d[k]);
				if (len == 0 || moved[k] >= len) {
					continue;
				}
				// the axis that is furthest behind schedule goes next
				double progress = (moved[k] + 0.5) / len;
				if (progress < best) {
					best = progress;
					axis = k;
				}
			}
			if (axis < 0) {
				break;
			}
			pos[axis] += d[axis] > 0 ? 1 : -1;
			moved[axis]++;
			out.add(new BlockPos(pos[0], pos[1], pos[2]));
		}
		return out;
	}
}
