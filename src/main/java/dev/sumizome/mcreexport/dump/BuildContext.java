package dev.sumizome.mcreexport.dump;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.RegistryOps;
import net.minecraft.SharedConstants;
import net.minecraft.world.level.storage.DataVersion;
import com.mojang.serialization.JsonOps;

import java.nio.file.Path;

/**
 * 一次导出共用的上下文：版本号、注册表视图、jar 索引、输出目录。
 *
 * 这里刻意**不持有 MinecraftServer**：服务端实例在 Fabric 的
 * DedicatedServerModInitializer 阶段还没挂到任何静态字段上，拿不到；
 * 而 Tags / 配方这类数据其实都能从 jar 里读原始 JSON 再自己合并，
 * 不依赖服务端已加载。这样导出在客户端模式、服务端模式、甚至裸 JVM 里
 * 行为一致——本地调试时不用起游戏，javac + java 就能跑通。
 */
public final class BuildContext {
	public final Gson gson;
	public final Path outDir;
	/** 版本信息，所有表都带上，方便下游判断这张表对应哪个版本。 */
	public final JsonObject meta;
	/** 由 BuiltInRegistries 现搭的注册表视图，用于给 Codec 提供 registry 上下文。 */
	public final RegistryAccess registries;
	public final RegistryOps<com.google.gson.JsonElement> ops;
	public final JarScanner jars;
	/** 是否要求把资源文件本体也复制出去（{@code -Dmcreexport.assets.copy=true}）。 */
	public final boolean copyAssets;

	public BuildContext(Gson gson, Path outDir, JarScanner jars, boolean copyAssets) {
		this.gson = gson;
		this.outDir = outDir;
		this.jars = jars;
		this.copyAssets = copyAssets;
		this.meta = newMeta();
		this.registries = RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);
		this.ops = RegistryOps.create(JsonOps.INSTANCE, this.registries);
	}

	private static JsonObject newMeta() {
		JsonObject meta = new JsonObject();
		try {
			net.minecraft.WorldVersion version = SharedConstants.getCurrentVersion();
			meta.addProperty("id", version.id());
			meta.addProperty("name", version.name());
			meta.addProperty("protocol", version.protocolVersion());
			DataVersion dv = version.dataVersion();
			meta.addProperty("dataVersion", dv == null ? -1 : dv.version());
			meta.addProperty("dataSeries", dv == null ? null : dv.series());
		} catch (Throwable t) {
			// 版本信息取不到不该让整次导出失败：下游看到 meta 缺失会自己降级。
			meta.addProperty("error", String.valueOf(t));
		}
		return meta;
	}

	/** 拿一份新的 meta 副本，避免多个表共享同一个可变对象被互相改坏。 */
	public JsonObject metaCopy() {
		return meta.deepCopy();
	}
}
