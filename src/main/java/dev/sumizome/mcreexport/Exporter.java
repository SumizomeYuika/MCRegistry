package dev.sumizome.mcreexport;

/**
 * 导出模组的核心逻辑，与入口点解耦。
 *
 * 只依赖原版类（Bootstrap / BuiltInRegistries / Block / Registry），
 * 不依赖 fabric-api，这样即使整合包里 fabric-api 版本和 26.1.2 对不上，
 * 导出这一步也不会被拖死。
 */
public final class Exporter {
	private Exporter() {
	}

	/** 是否已经导出过，防止 main + client 两条入口重复写。 */
	private static volatile boolean done = false;

	/**
	 * 导出全部注册表 + 方块状态表。
	 *
	 * 必须在 Bootstrap.bootStrap() 之后调用，否则 BuiltInRegistries 是空的。
	 * 返回写出的文件路径，失败抛异常（让 CI 直接红，而不是静默产出空文件）。
	 */
	public static java.nio.file.Path export() throws Exception {
		synchronized (Exporter.class) {
			if (done) {
				return null;
			}
			done = true;
		}

		com.google.gson.JsonObject root = new com.google.gson.JsonObject();

		// ---------- 0. 版本信息 ----------
		// 用 SharedConstants 拿真实版本号/协议号，不要写死 26.1.2：
		// 同一个模组也要能在别的版本上跑，写死会骗人。
		net.minecraft.WorldVersion version = net.minecraft.SharedConstants.getCurrentVersion();
		com.google.gson.JsonObject meta = new com.google.gson.JsonObject();
		meta.addProperty("id", version.id());
		meta.addProperty("name", version.name());
		meta.addProperty("protocol", version.protocolVersion());
		// dataVersion() 返回 record DataVersion，不是 int，要用 .version()
		net.minecraft.world.level.storage.DataVersion dv = version.dataVersion();
		meta.addProperty("dataVersion", dv == null ? -1 : dv.version());
		meta.addProperty("dataSeries", dv == null ? null : dv.series());
		root.add("meta", meta);

		// ---------- 1. 所有注册表的 id 列表 ----------
		com.google.gson.JsonObject registries = new com.google.gson.JsonObject();
		int registryCount = 0;
		int entryCount = 0;

		for (net.minecraft.resources.Identifier registryId : net.minecraft.core.registries.BuiltInRegistries.REGISTRY.keySet()) {
			net.minecraft.core.Registry<?> registry = net.minecraft.core.registries.BuiltInRegistries.REGISTRY.getValue(registryId);
			if (registry == null) {
				continue;
			}
			com.google.gson.JsonArray ids = new com.google.gson.JsonArray();
			for (Object entry : registry) {
				net.minecraft.resources.Identifier id = ((net.minecraft.core.Registry) registry).getKey(entry);
				if (id != null) {
					ids.add(id.toString());
					entryCount++;
				}
			}
			registries.add(registryId.toString(), ids);
			registryCount++;
		}
		root.add("registries", registries);

		// ---------- 2. 方块状态表（最重要） ----------
		// Block.BLOCK_STATE_REGISTRY 是扁平 id -> BlockState，区块包里的 palette
		// 用的就是这套 id。必须逐 id 走一遍，才能把 stateId 翻成方块名 + 属性。
		com.google.gson.JsonArray states = new com.google.gson.JsonArray();
		net.minecraft.core.IdMapper<net.minecraft.world.level.block.state.BlockState> stateRegistry = net.minecraft.world.level.block.Block.BLOCK_STATE_REGISTRY;

		// IdMapper 的 byId 对空洞返回 null，且没有直接的 size() 暴露出来。
		// 用 IdMap 的迭代器拿最大 id 不靠谱，这里靠「连续探测」：
		// 从 0 开始，连续 null 到一定数量就停。实际 Mojang 的表是连续无洞的，
		// 但 mod 可能因为 remap 留洞，所以允许中途有洞、只在末尾收尾。
		int id = 0;
		int trailingNulls = 0;
		while (trailingNulls < 256) {
			net.minecraft.world.level.block.state.BlockState state = stateRegistry.byId(id);
			if (state == null) {
				trailingNulls++;
				id++;
				continue;
			}
			trailingNulls = 0;
			com.google.gson.JsonObject obj = new com.google.gson.JsonObject();
			obj.addProperty("id", id);
			obj.addProperty("block", blockName(state));

			com.google.gson.JsonObject props = new com.google.gson.JsonObject();
			for (net.minecraft.world.level.block.state.properties.Property<?> property : state.getProperties()) {
				props.addProperty(property.getName(), propertyValueName(state, property));
			}
			if (!props.isEmpty()) {
				obj.add("properties", props);
			}
			states.add(obj);
			id++;
		}
		root.add("blockStates", states);

		// ---------- 3. 写盘 ----------
		String outPath = System.getProperty("mcreexport.out", "registry-export/registries.json");
		java.nio.file.Path out = java.nio.file.Paths.get(outPath);
		if (out.getParent() != null) {
			java.nio.file.Files.createDirectories(out.getParent());
		}
		com.google.gson.Gson gson = new com.google.gson.GsonBuilder().setPrettyPrinting().create();
		try (java.io.Writer writer = java.nio.file.Files.newBufferedWriter(out, java.nio.charset.StandardCharsets.UTF_8)) {
			gson.toJson(root, writer);
		}

		System.out.println("[mcreexport] registries=" + registryCount
				+ " entries=" + entryCount
				+ " blockStates=" + states.size()
				+ " -> " + out.toAbsolutePath());
		return out;
	}

	/** 方块的注册名，取不到就给个占位符，绝不抛异常打断整表导出。 */
	private static String blockName(net.minecraft.world.level.block.state.BlockState state) {
		try {
			net.minecraft.resources.Identifier id = net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(state.getBlock());
			return id != null ? id.toString() : "unknown:block";
		} catch (Throwable t) {
			return "unknown:block";
		}
	}

	/**
	 * 属性值的名字。
	 *
	 * Property#getName(T) 在 26.1 里是 public 的，但泛型是 T extends Comparable，
	 * 拿到的是 Property&lt;?&gt;，需要原始类型强转才能调用，所以这里用 raw type。
	 */
	@SuppressWarnings({"unchecked", "rawtypes"})
	private static String propertyValueName(net.minecraft.world.level.block.state.BlockState state,
			net.minecraft.world.level.block.state.properties.Property property) {
		try {
			Comparable value = (Comparable) state.getValue(property);
			return property.getName(value);
		} catch (Throwable t) {
			return "?";
		}
	}
}