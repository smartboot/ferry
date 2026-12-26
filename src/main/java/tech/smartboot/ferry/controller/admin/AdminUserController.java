/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织特别许可，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.controller.admin;

import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import tech.smartboot.feat.cloud.annotation.Autowired;
import tech.smartboot.feat.cloud.annotation.Controller;
import tech.smartboot.feat.cloud.annotation.PathParam;
import tech.smartboot.feat.cloud.annotation.RequestMapping;
import tech.smartboot.feat.cloud.annotation.RequestMethod;
import tech.smartboot.feat.core.common.HttpStatus;
import tech.smartboot.feat.core.common.exception.HttpException;
import tech.smartboot.feat.router.Context;
import tech.smartboot.ferry.persistence.entity.AdminUserDO;
import tech.smartboot.ferry.security.AdminAuth;
import tech.smartboot.ferry.service.AdminUserService;

import java.util.List;

/**
 * 管理员账户管理 API（{@code /admin/users}）与本人改密（{@code /admin/password}）。
 * <p>
 * 管理台专属面（{@code /admin} 前缀）：会话登录或 Bearer 服务令牌均可访问（见
 * {@link AdminInterceptor}）。密码哈希永不回显；账户停用/删除/改密后该账户已有
 * 会话在下次请求时自动失效。
 * <p>
 * 保护规则：不能停用/删除当前登录账户；至少保留一个启用的管理员账户。
 */
@Controller("admin")
public class AdminUserController {

    @Autowired
    private AdminUserService adminUserService;

    /**
     * {@code GET /admin/users}：管理员账户列表（不含密码哈希）。
     */
    @RequestMapping(value = "/users", method = RequestMethod.GET)
    public JSONObject list() {
        List<AdminUserDO> users = adminUserService.list();
        JSONObject response = new JSONObject();
        response.put("total", users.size());
        JSONArray items = new JSONArray();
        for (AdminUserDO user : users) {
            items.add(toJson(user));
        }
        response.put("items", items);
        return response;
    }

    /**
     * {@code POST /admin/users}：创建管理员账户（JSON body
     * {@code {"username": "...", "password": "...", "displayName": "..."}}）。
     */
    @RequestMapping(value = "/users", method = RequestMethod.POST)
    public JSONObject create(JSONObject body) {
        AdminUserDO user = adminUserService.create(
                body == null ? null : body.getString("username"),
                body == null ? null : body.getString("password"),
                body == null ? null : body.getString("displayName"));
        JSONObject json = toJson(user);
        json.put("message", "管理员已创建");
        return json;
    }

    /**
     * {@code PUT /admin/users/{id}}：修改显示名（JSON body {@code {"displayName": "..."}}）。
     */
    @RequestMapping(value = "/users/{id}", method = RequestMethod.PUT)
    public JSONObject update(@PathParam("id") Long id, JSONObject body) {
        AdminUserDO user = adminUserService.updateDisplayName(id,
                body == null ? null : body.getString("displayName"));
        JSONObject json = toJson(user);
        json.put("message", "管理员已更新");
        return json;
    }

    /**
     * {@code POST /admin/users/{id}/enable}：启用账户。
     */
    @RequestMapping(value = "/users/{id}/enable", method = RequestMethod.POST)
    public JSONObject enable(@PathParam("id") Long id) {
        adminUserService.setStatus(id, AdminUserService.STATUS_ACTIVE, null);
        return message("管理员已启用");
    }

    /**
     * {@code POST /admin/users/{id}/disable}：停用账户（不能停用当前登录账户，至少保留一个启用账户）。
     */
    @RequestMapping(value = "/users/{id}/disable", method = RequestMethod.POST)
    public JSONObject disable(Context ctx, @PathParam("id") Long id) {
        adminUserService.setStatus(id, AdminUserService.STATUS_DISABLED, currentUsername(ctx));
        return message("管理员已停用");
    }

    /**
     * {@code POST /admin/users/{id}/password}：管理员重置他人密码（JSON body {@code {"password": "..."}}）。
     */
    @RequestMapping(value = "/users/{id}/password", method = RequestMethod.POST)
    public JSONObject resetPassword(@PathParam("id") Long id, JSONObject body) {
        adminUserService.resetPassword(id, body == null ? null : body.getString("password"));
        return message("密码已重置");
    }

    /**
     * {@code DELETE /admin/users/{id}}：删除账户（不能删除当前登录账户，至少保留一个启用账户）。
     */
    @RequestMapping(value = "/users/{id}", method = RequestMethod.DELETE)
    public JSONObject delete(Context ctx, @PathParam("id") Long id) {
        adminUserService.delete(id, currentUsername(ctx));
        return message("管理员已删除");
    }

    /**
     * {@code POST /admin/password}：本人改密（JSON body
     * {@code {"currentPassword": "...", "newPassword": "..."}}）。
     * 当前会话同步新密码标记保持登录，其余会话自动失效。
     */
    @RequestMapping(value = "/password", method = RequestMethod.POST)
    public JSONObject changePassword(Context ctx, JSONObject body) {
        AdminUserDO user = adminUserService.changePassword(currentUsername(ctx),
                body == null ? null : body.getString("currentPassword"),
                body == null ? null : body.getString("newPassword"));
        ctx.session().put(AdminAuth.SESSION_PASSWORD_TAG, user.getPasswordHash());
        return message("密码已修改");
    }

    // ------------------------------------------------------------------ 内部

    private static String currentUsername(Context ctx) {
        return ctx.session().get(AdminAuth.SESSION_ADMIN);
    }

    private static JSONObject message(String text) {
        JSONObject json = new JSONObject();
        json.put("message", text);
        return json;
    }

    private static JSONObject toJson(AdminUserDO user) {
        JSONObject json = new JSONObject();
        json.put("id", user.getId());
        json.put("username", user.getUsername());
        json.put("displayName", user.getDisplayName());
        json.put("status", user.getStatus());
        json.put("createdAt", user.getCreatedAt() == null ? null : user.getCreatedAt().toString());
        json.put("updatedAt", user.getUpdatedAt() == null ? null : user.getUpdatedAt().toString());
        return json;
    }

    // ------------------------------------------------------------------ 注入（feat-cloud 装配与测试共用）

    public void setAdminUserService(AdminUserService adminUserService) {
        this.adminUserService = adminUserService;
    }
}
