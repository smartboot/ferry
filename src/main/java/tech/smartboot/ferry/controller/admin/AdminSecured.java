/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.controller.admin;

/**
 * 管理面安全标记：实现本接口的 Controller 由 {@link AdminAuthInterceptor} 统一鉴权
 * （{@code @Interceptors(AdminAuthInterceptor.class)} 类级绑定，方法签名带 {@code Context}
 * 参数即被校验——没有 Context 的方法（启动期注册 RouterHandler 的调用）放行，由各自
 * handler 裁决或本就是公开静态页）。
 * <p>
 * 目前实现：{@link AdminController}（{@code /admin/*}）与 {@code api} 包下四个
 * {@code /api/v1/*} CRUD Controller。鉴权口径一致：{@code Authorization: Bearer}
 * 对 {@code admin.api-keys}（常量时间比对，fail-closed 404）。
 */
public interface AdminSecured {
}
