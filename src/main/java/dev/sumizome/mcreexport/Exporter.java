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
	 * 等注册表稳定后导出，然后结束进程。
	 *
	 * 为什么必须等：所有模组的 onInitialize 是在同一个线程里按顺序同步执行的。
	 * 如果本模组的入口点排在前面，直接导就会漏掉后面那些模组注册的方块——
	 * 而且不会报错，只会少几百个 state 让所有 id 都错位。
	 *
	 * 判据：Block.BLOCK_STATE_REGISTRY 的条目数连续若干次采样不再变化，
	 * 认为所有模组都注册完了。方块只能在 entrypoint 阶段注册（之后注册会抛异常），
	 * 所以稳定即完整。
	 *
	 * 在后台线程跑，不阻塞加载流程。
	 */
	public static void exportWhenStable(int stableSamples, long intervalMs) {
		Thread t = new Thread(() -> {
			try {
				int last = -1;
				int same = 0;
				int polls = 0;
				while (same < stableSamples) {
					Thread.sleep(intervalMs);
					polls++;
					int n = countBlockStates();
					if (n == last) {
						same++;
					} else {
						same = 0;
						last = n;
					}
					if (polls % 25 == 0) {
						System.out.println("[mcreexport] 等待注册表稳定… 当前 " + n + " 个方块状态（已稳定 " + same + "/" + stableSamples + " 次）");
					}
					// 保险：最多等 3 分钟，避免因为某个模组持续注册而永远不导出
					if (polls > 900) {
						System.out.println("[mcreexport] 等待超时，按当前状态导出");
						break;
					}
				}
				System.out.println("[mcreexport] 注册表稳定，开始导出");

				// 再让出一点时间：有些模组在 onInitialize 之后还会往
				// 其它注册表（如 item / entity_type）补条目。
				Thread.sleep(1500);
				export();
				System.out.println("[mcreexport] 导出完成，退出进程");
			} catch (Throwable e) {
				e.printStackTrace();
				Runtime.getRuntime().halt(2);
				return;
			}
			Runtime.getRuntime().halt(0);
		}, "mcreexport-waiter");
		t.setDaemon(true);
		t.start();
	}

	/** 当前方块状态表里有多少个条目。用于判断注册是否还在进行。 */
	private static int countBlockStates() {
		// IdMap 是 Iterable（iterator() 已过滤掉 null），直接数比按 id 探测快得多。
		int n = 0;
		for (Object ignored : net.minecraft.world.level.block.Block.BLOCK_STATE_REGISTRY) {
			n++;
		}
		return n;
	}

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