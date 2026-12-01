package dev.sumizome.mcreexport;

/**
 * 客户端入口。
 *
 * 客户端的 onInitializeClient 也是有顺序的，不能在这里直接导。
 * 和 ServerEntry 一样：只挂兜底计时器，真正的导出交给迟到的入口点。
 *
 * 客户端目前没有 CI 任务跑（要窗口、要 LWJGL），这个类主要是为了
 * 在本地开着游戏时也能导一份出来。
 */
public class ClientEntry implements net.fabricmc.api.ClientModInitializer {
	@Override
	public void onInitializeClient() {
		Exporter.exportAsFallbackAfter(180_000L);
	}
}