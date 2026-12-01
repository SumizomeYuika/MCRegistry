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
 *
 * 关键：不能在这里直接导。
 * 所有模组的 onInitialize 在同一个线程里按顺序同步执行，本模组排在前面的
 * 话，后面模组注册的方块全都还没进 BLOCK_STATE_REGISTRY。直接导不会报错，
 * 只会产出一张少了几百个方块、所有 id 都错位的表——最危险的那种 bug。
 * 所以交给后台线程等注册表稳定再导。
 */
public class ServerEntry implements net.fabricmc.api.ModInitializer {
	@Override
	public void onInitialize() {
		// Bootstrap.bootStrap() 在 entrance 之前已经跑完（见 Main.main），
		// 但不代表所有模组都注册完了。等稳定。
		// 不 halt 在这里：进程继续往下走，服务端正常启动；
		// 后台线程导完才 halt。
		Exporter.exportWhenStable(12, 500);
	}
}