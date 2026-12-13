package dev.sumizome.mcreexport;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.sumizome.mcreexport.dump.AssetDump;
import dev.sumizome.mcreexport.dump.BlockDump;
import dev.sumizome.mcreexport.dump.BuildContext;
import dev.sumizome.mcreexport.dump.ChannelDump;
import dev.sumizome.mcreexport.dump.DimensionDump;
import dev.sumizome.mcreexport.dump.Dumper;
import dev.sumizome.mcreexport.dump.GuiDump;
import dev.sumizome.mcreexport.dump.ItemDump;
import dev.sumizome.mcreexport.dump.JarScanner;
import dev.sumizome.mcreexport.dump.LangDump;
import dev.sumizome.mcreexport.dump.RecipeDump;
import dev.sumizome.mcreexport.dump.TagDump;

import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 导出模组的核心逻辑，与入口点解耦。
 *
 * 只依赖原版类（Bootstrap / BuiltInRegistries / Block / Registry）和 gson，
 * 不依赖 fabric-api，这样即使整合包里 fabric-api 版本和 26.1.2 对不上，
 * 导出这一步也不会被拖死。
 *
 * 产出一组表，每张表一个文件（见 {@link #dumpers()}）：
 * <pre>
 * registries.json   版本 + 注册表清单 + 方块状态表（区块 id 的唯一权威来源）
 * blocks.json       方块属性与挖掘需求
 * tags.json         标签（挖掘工具/等级、物品分类的原始依据）
 * items.json        物品与默认数据组件
 * recipes.json      全部配方
 * translations.json 语言表
 * assets.json       方块贴图/模型索引
 * gui.json          菜单类型、GUI 贴图与槽位
 * channels.json     声明的网络通道
 * </pre>
 */
public final class Exporter {
	private Exporter() {
	}

	/** 是否已经导出过，防止 main + client 两条入口重复写。 */
	private static volatile boolean done = false;
	/** 运行中的服务端；只有收到 SERVER_STARTED 后才非空。 */
	private static volatile Object server;

	/**
	 * 兜底导出：如果迟到的入口点没被触发（比如别的模组把 server/client
	 * 入口点流程搞崩了），等一段时间后仍然导一次，免得 CI 白跑。
	 *
	 * 注意这里**不能**用轮询猜稳定。轮询的判据是「方块状态数连续 N 次不变」，
	 * 而注册过程中完全可能出现停顿（某个模组在算东西），一停顿就会被误判成
	 * 「稳定了」，导出一张缺了几百个方块、id 全部错位的表——不报错，最危险。
	 * 所以固定等一个足够长的时间，那时注册表早已冻结。
	 */
	public static void exportAsFallbackAfter(long delayMs) {
		Thread t = new Thread(() -> {
			try {
				Thread.sleep(delayMs);
				System.out.println("[mcreexport] 兜底导出触发（迟到的入口点没被调用）");
				export();
				System.out.println("[mcreexport] 兜底导出完成，退出进程");
				Runtime.getRuntime().halt(0);
			} catch (Throwable e) {
				e.printStackTrace();
				Runtime.getRuntime().halt(2);
			}
		}, "mcreexport-fallback");
		t.setDaemon(true);
		t.start();
	}

	/**
	 * 同步导出并结束进程。给 server / client 入口点用。
	 *
	 * 为什么这时候可以放心导：这两类入口点由 Fabric 在所有 main entrypoint
	 * 都跑完之后才调用，此时方块注册早已全部完成（注册表也已冻结，再注册
	 * 会直接抛异常）。比起轮询猜稳定，这个时刻判定是确定性的。
	 */
	public static void attachServer(Object s) {
		server = s;
	}

	/** 给 DimensionDump 用；没挂上服务端时返回 null。 */
	public static Object currentServer() {
		return server;
	}

	public static void exportAndHalt(String tag) {
		try {
			System.out.println("[mcreexport] " + tag + " 入口点触发，开始导出");
			export();
			System.out.println("[mcreexport] 导出完成，退出进程");
			Runtime.getRuntime().halt(0);
		} catch (Throwable e) {
			e.printStackTrace();
			Runtime.getRuntime().halt(2);
		}
	}

	/** 全部导出器。新增一类数据只需要在这里挂一个实现。 */
	private static List<Dumper> dumpers() {
		List<Dumper> list = new ArrayList<>();
		list.add(new BlockDump());
		list.add(new TagDump());
		list.add(new ItemDump());
		list.add(new RecipeDump());
		list.add(new LangDump());
		list.add(new AssetDump());
		list.add(new ChannelDump());
		list.add(new GuiDump());
		list.add(new DimensionDump());
		return list;
	}

	/**
	 * 导出全部数据。
	 *
	 * 必须在 Bootstrap.bootStrap() 之后调用，否则 BuiltInRegistries 是空的。
	 * 返回主文件路径，失败抛异常（让 CI 直接红，而不是静默产出空文件）。
	 */
	public static Path export() throws Exception {
		synchronized (Exporter.class) {
			if (done) {
				return null;
			}
			done = true;
		}

		Gson gson = new GsonBuilder().setPrettyPrinting().create();
		Path outDir = resolveOutDir();
		Files.createDirectories(outDir);

		try (JarScanner jars = JarScanner.discover()) {
			System.out.println("[mcreexport] 索引 jar " + jars.jarCount() + " 个: " + jars.jarNames());
			boolean copyAssets = Boolean.parseBoolean(System.getProperty("mcreexport.assets.copy", "false"));
			BuildContext ctx = new BuildContext(gson, outDir, jars, copyAssets);

			// ---------- 主表：版本 + 注册表 + 方块状态 ----------
			JsonObject core = new JsonObject();
			core.add("meta", ctx.metaCopy());
			exportRegistries(core);
			exportBlockStates(core);

			Path main = write(gson, outDir, "registries", core);

			// 兼容老用法：-Dmcreexport.out 指定单一文件时，主表再写一份过去。
			String single = System.getProperty("mcreexport.out", "");
			if (!single.isBlank()) {
				Path explicit = Paths.get(single);
				if (!explicit.toAbsolutePath().normalize().equals(main.toAbsolutePath().normalize())) {
					if (explicit.getParent() != null) {
						Files.createDirectories(explicit.getParent());
					}
					try (Writer w = Files.newBufferedWriter(explicit, StandardCharsets.UTF_8)) {
						gson.toJson(core, w);
					}
					System.out.println("[mcreexport] 主表另存 " + explicit.toAbsolutePath());
				}
			}

			// ---------- 其余各表 ----------
			Set<String> only = selectedTables();
			for (Dumper dumper : dumpers()) {
				if (!only.isEmpty() && !only.contains(dumper.name())) {
					continue;
				}
				long t0 = System.currentTimeMillis();
				try {
					JsonObject out = dumper.dump(ctx);
					if (out == null) {
						System.out.println("[mcreexport] " + dumper.name() + ": 当前环境不适用，跳过");
						continue;
					}
					Path p = write(gson, outDir, dumper.name(), out);
					System.out.println("[mcreexport] " + dumper.name() + " -> " + p.toAbsolutePath()
							+ " (" + Files.size(p) / 1024 + " KB, "
							+ (System.currentTimeMillis() - t0) + " ms)");
				} catch (Throwable t) {
					// 一张表挂了不该让整次导出前功尽弃，但也绝不能静默：
					// 写一份带 error 的文件，verify 脚本会把它当失败。
					System.err.println("[mcreexport] " + dumper.name() + " 导出失败: " + t);
					t.printStackTrace();
					JsonObject err = new JsonObject();
					err.add("meta", ctx.metaCopy());
					err.addProperty("error", String.valueOf(t));
					write(gson, outDir, dumper.name(), err);
				}
			}
			return main;
		}
	}

	// ---------------------------------------------------------------- 各类数据

	/** 所有注册表的 id 列表。 */
	private static void exportRegistries(JsonObject root) {
		JsonObject registries = new JsonObject();
		int registryCount = 0;
		int entryCount = 0;

		for (net.minecraft.resources.Identifier registryId : net.minecraft.core.registries.BuiltInRegistries.REGISTRY.keySet()) {
			net.minecraft.core.Registry<?> registry = net.minecraft.core.registries.BuiltInRegistries.REGISTRY.getValue(registryId);
			if (registry == null) {
				continue;
			}
			JsonArray ids = new JsonArray();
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
		root.addProperty("registry_count", registryCount);
		root.addProperty("entry_count", entryCount);
	}

	/**
	 * 方块状态表（最重要）。
	 *
	 * Block.BLOCK_STATE_REGISTRY 是扁平 id -> BlockState，区块包里的 palette
	 * 用的就是这套 id。必须逐 id 走一遍，才能把 stateId 翻成方块名 + 属性。
	 */
	private static void exportBlockStates(JsonObject root) {
		JsonArray states = new JsonArray();
		net.minecraft.core.IdMapper<net.minecraft.world.level.block.state.BlockState> stateRegistry =
				net.minecraft.world.level.block.Block.BLOCK_STATE_REGISTRY;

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
			JsonObject obj = new JsonObject();
			obj.addProperty("id", id);
			obj.addProperty("block", blockName(state));

			JsonObject props = new JsonObject();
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
		root.addProperty("block_state_count", states.size());
	}

	// ---------------------------------------------------------------- 工具

	/** 输出目录：显式 outdir 优先，其次 out 文件所在目录，最后默认 registry-export。 */
	private static Path resolveOutDir() {
		String dir = System.getProperty("mcreexport.outdir", "");
		if (!dir.isBlank()) {
			return Paths.get(dir);
		}
		String single = System.getProperty("mcreexport.out", "");
		if (!single.isBlank()) {
			Path parent = Paths.get(single).toAbsolutePath().getParent();
			if (parent != null) {
				return parent.resolve("tables");
			}
		}
		return Paths.get("registry-export");
	}

	private static Set<String> selectedTables() {
		String only = System.getProperty("mcreexport.only", "");
		Set<String> set = new LinkedHashSet<>();
		if (!only.isBlank()) {
			Arrays.stream(only.split(",")).map(String::trim).filter(s -> !s.isEmpty()).forEach(set::add);
		}
		return set;
	}

	private static Path write(Gson gson, Path dir, String name, JsonObject json) throws Exception {
		Path out = dir.resolve(name + ".json");
		try (Writer writer = Files.newBufferedWriter(out, StandardCharsets.UTF_8)) {
			gson.toJson(json, writer);
		}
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
