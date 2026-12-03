package dev.sumizome.mcreexport.dump;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 从所有 jar 里读出标签文件并合并成一份「标签 → 成员」的表。
 *
 * 为什么不用 Registry 上已经解析好的标签：那需要服务端把数据包重载过一遍，
 * 而导出发生在入口点，服务端实例还拿不到（见 {@link BuildContext}）。
 * 标签的合并规则本身很简单（并集，{@code replace:true} 先清空），
 * 自己合一遍反而稳定：不依赖重载时序，纯服务端/客户端跑出来完全一致。
 *
 * 合并语义与官方一致：同名标签的文件按 jar 顺序叠加；{@code #} 开头的引用
 * 在最后做定点展开，所以跨命名空间的 {@code #c:xxx} 也能正确展开。
 */
public final class TagIndex {
	/** kind（block/item/fluid/...）→ 标签 id → 展开后的成员 id 集合。 */
	private final Map<String, Map<String, Set<String>>> byKind;
	/** kind → 成员 id → 包含它的标签集合（预先反转，查「这个方块有哪些标签」是 O(1)）。 */
	private final Map<String, Map<String, Set<String>>> reverse;

	private TagIndex(Map<String, Map<String, Set<String>>> byKind) {
		this.byKind = byKind;
		this.reverse = new HashMap<>();
		for (Map.Entry<String, Map<String, Set<String>>> kindEntry : byKind.entrySet()) {
			Map<String, Set<String>> rev = new HashMap<>();
			for (Map.Entry<String, Set<String>> tagEntry : kindEntry.getValue().entrySet()) {
				for (String member : tagEntry.getValue()) {
					rev.computeIfAbsent(member, k -> new LinkedHashSet<>()).add(tagEntry.getKey());
				}
			}
			this.reverse.put(kindEntry.getKey(), rev);
		}
	}

	public static TagIndex build(JarScanner jars) {
		// 第一遍：按 jar 优先级收集原始文件（JarScanner.paths 已按路径排序，
		// 同名标签的多个来源会在下面的 merge 阶段按出现顺序叠加）。
		Map<String, Map<String, List<JsonObject>>> raw = new LinkedHashMap<>();
		Map<String, Map<String, List<String>>> order = new LinkedHashMap<>();

		for (String path : jars.paths("data/", ".json")) {
			// data/<ns>/tags/<kind>/<...>.json
			String[] parts = path.split("/");
			if (parts.length < 5 || !"tags".equals(parts[2])) {
				continue;
			}
			String kind = parts[3];
			StringBuilder name = new StringBuilder().append(parts[1]).append(':');
			for (int i = 4; i < parts.length; i++) {
				if (i > 4) {
					name.append('/');
				}
				name.append(parts[i]);
			}
			String tagId = name.toString().replaceAll("\\.json$", "");
			// 必须用 readAll 而不是 read：同一个 data/minecraft/tags/... 文件
			// 可能同时存在于原版 jar 和多个模组 jar 里，read 只给赢家那份，
			// 结果就是「几个模组各加了几条」被误读成「整张表被最后一个覆盖」。
			List<String> srcJars = jars.sources(path);
			List<byte[]> all = jars.readAll(path);
			for (int i = 0; i < all.size(); i++) {
				JsonObject json = readJson(all.get(i));
				if (json == null) {
					continue;
				}
				raw.computeIfAbsent(kind, k -> new LinkedHashMap<>())
						.computeIfAbsent(tagId, k -> new ArrayList<>())
						.add(json);
				order.computeIfAbsent(kind, k -> new LinkedHashMap<>())
						.computeIfAbsent(tagId, k -> new ArrayList<>())
						.add(i < srcJars.size() ? srcJars.get(i) : "?");
			}
		}

		// 第二遍：合并（并集 / replace 清空），先不展开引用。
		Map<String, Map<String, Set<String>>> merged = new LinkedHashMap<>();
		for (Map.Entry<String, Map<String, List<JsonObject>>> kindEntry : raw.entrySet()) {
			Map<String, Set<String>> tags = new LinkedHashMap<>();
			for (Map.Entry<String, List<JsonObject>> e : kindEntry.getValue().entrySet()) {
				Set<String> members = new LinkedHashSet<>();
				for (JsonObject file : e.getValue()) {
					boolean replace = file.has("replace") && file.get("replace").getAsBoolean();
					if (replace) {
						members.clear();
					}
					for (String v : values(file)) {
						members.add(v);
					}
				}
				tags.put(e.getKey(), members);
			}
			merged.put(kindEntry.getKey(), tags);
		}

		// 第三遍：定点展开 "#tag" 引用。
		Map<String, Map<String, Set<String>>> expanded = new LinkedHashMap<>();
		for (Map.Entry<String, Map<String, Set<String>>> kindEntry : merged.entrySet()) {
			String kind = kindEntry.getKey();
			Map<String, Set<String>> tags = kindEntry.getValue();
			Map<String, Set<String>> out = new LinkedHashMap<>();
			for (String tagId : tags.keySet()) {
				out.put(tagId, expand(kind, tagId, tags, new LinkedHashSet<>()));
			}
			expanded.put(kind, out);
		}
		return new TagIndex(expanded);
	}

	private static Set<String> expand(String kind, String tagId, Map<String, Set<String>> all, Set<String> visiting) {
		Set<String> result = new LinkedHashSet<>();
		Set<String> members = all.get(tagId);
		if (members == null || !visiting.add(tagId)) {
			// 循环引用（真实数据里出现过）直接当空，别死循环。
			return result;
		}
		for (String member : members) {
			if (member.startsWith("#")) {
				String ref = normalize(member.substring(1));
				result.addAll(expand(kind, ref, all, visiting));
			} else {
				result.add(normalize(member));
			}
		}
		visiting.remove(tagId);
		return result;
	}

	private static List<String> values(JsonObject file) {
		List<String> out = new ArrayList<>();
		JsonElement values = file.get("values");
		if (values == null || !values.isJsonArray()) {
			return out;
		}
		for (JsonElement el : values.getAsJsonArray()) {
			if (el.isJsonPrimitive()) {
				out.add(el.getAsString());
			} else if (el.isJsonObject()) {
				JsonObject obj = el.getAsJsonObject();
				if (obj.has("id")) {
					out.add(obj.get("id").getAsString());
				}
			}
		}
		return out;
	}

	private static String normalize(String id) {
		return id.indexOf(':') >= 0 ? id : "minecraft:" + id;
	}

	private static JsonObject readJson(byte[] data) {
		if (data == null) {
			return null;
		}
		try {
			return JsonParser.parseString(new String(data, StandardCharsets.UTF_8)).getAsJsonObject();
		} catch (Throwable t) {
			return null;
		}
	}

	// ---------------------------------------------------------------- 查询

	public Set<String> kinds() {
		return byKind.keySet();
	}

	public Map<String, Set<String>> tags(String kind) {
		return byKind.getOrDefault(kind, Map.of());
	}

	/** 某个成员（如 minecraft:stone）属于 {@code kind} 下的哪些标签。 */
	public Set<String> tagsOf(String kind, String memberId) {
		return reverse.getOrDefault(kind, Map.of()).getOrDefault(memberId, Set.of());
	}

	public int tagCount() {
		int n = 0;
		for (Map<String, Set<String>> tags : byKind.values()) {
			n += tags.size();
		}
		return n;
	}

	/** 导出成 JSON：{ "block": { "minecraft:mineable/pickaxe": ["minecraft:stone", ...] } }。 */
	public JsonObject toJson(Set<String> onlyKinds) {
		JsonObject root = new JsonObject();
		for (Map.Entry<String, Map<String, Set<String>>> kindEntry : byKind.entrySet()) {
			if (onlyKinds != null && !onlyKinds.isEmpty() && !onlyKinds.contains(kindEntry.getKey())) {
				continue;
			}
			JsonObject tags = new JsonObject();
			List<String> names = new ArrayList<>(kindEntry.getValue().keySet());
			names.sort(Comparator.naturalOrder());
			for (String name : names) {
				JsonArray arr = new JsonArray();
				List<String> members = new ArrayList<>(kindEntry.getValue().get(name));
				members.sort(Comparator.naturalOrder());
				members.forEach(arr::add);
				tags.add(name, arr);
			}
			root.add(kindEntry.getKey(), tags);
		}
		return root;
	}
}
