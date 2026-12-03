package dev.sumizome.mcreexport.dump;

import com.google.gson.JsonObject;

import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * 标签表：{@code {"block": {"minecraft:mineable/pickaxe": [...]}}}。
 *
 * 这就是「挖掘需求」的原始数据，也是判断「这个物品能不能放进某格」、
 * 「这个方块属于哪一类」的依据。默认导出 block / item / fluid 三类
 * （其余如 function、advancement 之类对 bot 没意义，而且体积大），
 * 需要全部时传 {@code -Dmcreexport.tags=*}。
 */
public final class TagDump implements Dumper {
	@Override
	public String name() {
		return "tags";
	}

	@Override
	public JsonObject dump(BuildContext ctx) {
		JsonObject root = new JsonObject();
		root.add("meta", ctx.metaCopy());

		String spec = System.getProperty("mcreexport.tags", "block,item,fluid");
		Set<String> kinds = new LinkedHashSet<>();
		if (!"*".equals(spec.trim())) {
			Arrays.stream(spec.split(",")).map(String::trim).filter(s -> !s.isEmpty()).forEach(kinds::add);
		}

		TagIndex index = TagIndex.build(ctx.jars);
		root.add("tags", index.toJson(kinds));
		root.addProperty("tag_count", index.tagCount());
		root.addProperty("kinds", String.join(",", index.kinds()));
		return root;
	}
}
