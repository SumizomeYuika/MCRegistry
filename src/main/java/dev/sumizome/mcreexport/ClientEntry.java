package dev.sumizome.mcreexport;

/**
 * 客户端入口（client）。
 *
 * 不用 ClientLifecycleEvents（那是 fabric-api 的东西），直接用 Loader 的
 * ClientModInitializer。onInitializeClient 在客户端初始化阶段跑，
 * 此时 Bootstrap 已完成，注册表可用。
 *
 * 注意：客户端可能还会 lazily 加载资源，但注册表在初始化时就是完整的，
 * 不需要额外等待。真要等，就等 MinecraftClient 跑起来之后的线程里做。
 */
public class ClientEntry implements net.fabricmc.api.ClientModInitializer {
	@Override
	public void onInitializeClient() {
		try {
			Exporter.export();
		} catch (Throwable t) {
			t.printStackTrace();
			Runtime.getRuntime().halt(2);
		}
	}
}