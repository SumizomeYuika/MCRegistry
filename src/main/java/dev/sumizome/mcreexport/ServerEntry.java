package dev.sumizome.mcreexport;

/**
 * 服务端入口（main）。
 *
 * 为什么服务端也导：服务端启动后 Bootstrap 一定跑过，而且服务端加载的是
 * 完整数据包，注册表条目最全。CI 里跑服务端比跑客户端稳得多——客户端要
 * 窗口、要资源、要 LWJGL。
 *
 * 用 net.fabricmc.api.ModInitializer，这是 Loader 自带的入口点接口，
 * 不需要 fabric-api。
 */
public class ServerEntry implements net.fabricmc.api.ModInitializer {
	@Override
	public void onInitialize() {
		// onInitialize 在 Bootstrap 之后、服务端开始处理逻辑之前调用，
		// 此时 BuiltInRegistries 已填满，可以直接导。
		try {
			Exporter.export();
		} catch (Throwable t) {
			// 导出失败必须让进程非 0 退出，否则 CI 会把空结果当成成功提交。
			t.printStackTrace();
			Runtime.getRuntime().halt(2);
		}

		// 没有别的活要干，导出完直接退出，别让服务端卡在那里等 stdin。
		Runtime.getRuntime().halt(0);
	}
}