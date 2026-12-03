package dev.sumizome.mcreexport.dump;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/**
 * 方块属性表：硬度、抗爆、要不要正确工具、光照、以及「挖掘需求」。
 *
 * 挖掘需求由两部分拼出来：
 * <ul>
 *   <li>数值来自 {@link BlockState#getDestroySpeed} 与
 *       {@link BlockState#requiresCorrectToolForDrops()}；</li>
 *   <li>「用什么工具、最低什么等级」来自标签
 *       {@code mineable/*} 与 {@code needs_*_tool}（见 {@link TagIndex}）。</li>
 * </ul>
 * 原版里没有「这个方块需要什么工具」这样的字段，全是标签 + 代码里的判断，
 * 所以这里把标签翻成一个直接可用的 {@code tool} 字段，省得下游再学一遍规则。
 */
public final class BlockDump implements Dumper {
	@Override
	public String name() {
		return "blocks";
	}

	@Override
	public JsonObject dump(BuildContext ctx) {
		JsonObject root = new JsonObject();
		root.add("meta", ctx.metaCopy());

		TagIndex tags = TagIndex.build(ctx.jars);

		JsonObject blocks = new JsonObject();
		int ok = 0;
		int failed = 0;

		for (Identifier id : BuiltInRegistries.BLOCK.keySet()) {
			Block block = BuiltInRegistries.BLOCK.getValue(id);
			if (block == null) {
				continue;
			}
			try {
				blocks.add(id.toString(), one(block, id, tags));
				ok++;
			} catch (Throwable t) {
				// 单个方块出问题就记一条，别让整张表空掉。
				JsonObject err = new JsonObject();
				err.addProperty("error", String.valueOf(t));
				blocks.add(id.toString(), err);
				failed++;
			}
		}

		root.add("blocks", blocks);
		root.addProperty("count", ok);
		if (failed > 0) {
			root.addProperty("failed", failed);
		}
		return root;
	}

	private static JsonObject one(Block block, Identifier id, TagIndex tags) {
		BlockState state = block.defaultBlockState();
		JsonObject o = new JsonObject();

		// 硬度：getDestroySpeed 对少数方块会解引用 level，传 null 会 NPE，所以兜住。
		Float hardness = null;
		try {
			hardness = state.getDestroySpeed(null, null);
		} catch (Throwable ignored) {
			// 拿不到就留空，下游按「未知」处理。
		}
		if (hardness != null) {
			o.addProperty("hardness", hardness);
		}

		try {
			o.addProperty("resistance", block.getExplosionResistance());
		} catch (Throwable ignored) {
			// 有的模组方块会读世界，忽略。
		}

		o.addProperty("requires_correct_tool", state.requiresCorrectToolForDrops());
		o.addProperty("light", state.getLightEmission());
		o.addProperty("air", state.isAir());
		o.addProperty("ticking", state.isRandomlyTicking());
		o.addProperty("states", block.getStateDefinition().getPossibleStates().size());
		o.addProperty("id", BuiltInRegistries.BLOCK.getId(block));

		Integer mapColor = null;
		try {
			mapColor = state.getMapColor(null, null).id;
		} catch (Throwable ignored) {
			// 同 hardness，拿不到就不写。
		}
		if (mapColor != null) {
			o.addProperty("map_color", mapColor);
		}

		// ---- 挖掘需求：工具类型 + 最低等级 ----
		Set<String> tagIds = tags.tagsOf("block", id.toString());
		if (!tagIds.isEmpty()) {
			JsonArray arr = new JsonArray();
			new TreeSet<>(tagIds).forEach(arr::add);
			o.add("tags", arr);
		}

		String tool = toolType(tagIds);
		if (tool != null) {
			o.addProperty("tool", tool);
		}
		String tier = toolTier(tagIds);
		if (tier != null) {
			// 需要正确工具但没有任何 needs_* 标签 = 木/金工具就够。
			o.addProperty("min_tier", tier);
		}
		return o;
	}

	/** mineable/* 标签 → 工具类型；多个同时命中时按原版优先级取第一个。 */
	private static String toolType(Set<String> tags) {
		String[][] map = {
				{"minecraft:mineable/pickaxe", "pickaxe"},
				{"minecraft:mineable/axe", "axe"},
				{"minecraft:mineable/shovel", "shovel"},
				{"minecraft:mineable/hoe", "hoe"},
				{"minecraft:mineable/shears", "shears"},
				{"minecraft:mineable/sword", "sword"},
		};
		for (String[] pair : map) {
			if (tags.contains(pair[0])) {
				return pair[1];
			}
		}
		return null;
	}

	/** needs_*_tool → 最低工具等级。没有 needs 标签但要求正确工具，就是 0 级（木/金）。 */
	private static String toolTier(Set<String> tags) {
		if (tags.contains("minecraft:needs_diamond_tool")) {
			return "diamond";
		}
		if (tags.contains("minecraft:needs_iron_tool")) {
			return "iron";
		}
		if (tags.contains("minecraft:needs_stone_tool")) {
			return "stone";
		}
		// 原版 26.1 还有 needs_netherite_tool 之类的新标签，按前缀兜底。
		for (String tag : tags) {
			if (tag.startsWith("minecraft:needs_") && tag.endsWith("_tool")) {
				List<String> parts = new ArrayList<>(List.of(tag.substring("minecraft:needs_".length()).split("_")));
				parts.remove(parts.size() - 1);
				return String.join("_", parts);
			}
		}
		return null;
	}
}
