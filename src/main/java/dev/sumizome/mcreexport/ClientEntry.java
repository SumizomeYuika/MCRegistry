package dev.sumizome.mcreexport;

/**
 * 客户端入口。
 *
 * 与 ServerEntry 同样不能直接导：客户端的 onInitializeClient 也是
 * 按加载顺序同步跑的，排在后面的模组还没注册。统一走等待稳定逻辑。
 */
public class ClientEntry implements net.fabricmc.api.ClientModInitializer {
	@Override
	public void onInitializeClient() {
		Exporter.exportWhenStable(12, 500);
	}
}