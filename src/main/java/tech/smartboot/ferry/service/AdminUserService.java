/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织特别许可，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.service;

import tech.smartboot.feat.cloud.annotation.Autowired;
import tech.smartboot.feat.cloud.annotation.Bean;
import tech.smartboot.feat.cloud.annotation.PostConstruct;
import tech.smartboot.feat.core.common.HttpStatus;
import tech.smartboot.feat.core.common.exception.HttpException;
import tech.smartboot.ferry.persistence.entity.AdminUserDO;
import tech.smartboot.ferry.persistence.mapper.AdminUserMapper;
import tech.smartboot.ferry.security.PasswordHasher;

import java.security.SecureRandom;
import java.util.Base64;
import java.util.List;

/**
 * 管理员账户服务：登录校验、账户管理、改密与首次启动引导。
 * <ul>
 *   <li><b>首次引导</b>（{@code @PostConstruct}）：{@code admin_users} 为空时自动创建
 *       {@code admin} 账户，随机初始密码打印到启动日志——凭证不入配置文件。</li>
 *   <li><b>登录校验</b>：按用户名查库，仅 {@code active} 账户可通过 PBKDF2 哈希校验。</li>
 *   <li><b>会话校验</b>：用户仍存在、启用中、且密码哈希与登录时一致——停用/删除/改密后
 *       旧会话在下次请求时自动失效。</li>
 *   <li><b>账户保护</b>：不能停用/删除当前登录账户；至少保留一个启用的管理员。</li>
 * </ul>
 * order=2：晚于 ConfigCenter(1)，装配时 MyBatis Mapper 已就位。
 */
@Bean(value = "adminUserService", order = 2)
public final class AdminUserService {

    public static final String STATUS_ACTIVE = "active";
    public static final String STATUS_DISABLED = "disabled";

    private static final int MIN_PASSWORD_LENGTH = 8;
    private static final int MAX_PASSWORD_LENGTH = 128;
    private static final int MAX_USERNAME_LENGTH = 64;

    private static final SecureRandom RANDOM = new SecureRandom();
    /** 用户不存在/停用时也做一次等价哈希校验，避免通过响应耗时枚举用户名 */
    private static final String DUMMY_HASH = PasswordHasher.hash("ferry-timing-equalizer");

    @Autowired
    private AdminUserMapper adminUserMapper;

    @PostConstruct
    public void init() {
        if (adminUserMapper.count() > 0) {
            return;
        }
        String password = randomPassword();
        adminUserMapper.insert(new AdminUserDO("admin", PasswordHasher.hash(password), "管理员"));
        System.out.println();
        System.out.println("  ============================================================");
        System.out.println("  首次启动：已创建初始管理员账户");
        System.out.println("    用户名  : admin");
        System.out.println("    初始密码: " + password);
        System.out.println("    请登录后在「系统设置」中修改密码。");
        System.out.println("  ============================================================");
        System.out.println();
    }

    // ------------------------------------------------------------------ 登录与会话

    /**
     * 校验用户名 + 密码：成功返回账户，失败（不存在/已停用/密码错误）一律返回 null。
     */
    public AdminUserDO authenticate(String username, String password) {
        if (username == null || username.trim().isEmpty() || password == null) {
            return null;
        }
        AdminUserDO user = adminUserMapper.selectByUsername(username.trim());
        if (user == null || !STATUS_ACTIVE.equals(user.getStatus())) {
            PasswordHasher.verify(password, DUMMY_HASH);
            return null;
        }
        return PasswordHasher.verify(password, user.getPasswordHash()) ? user : null;
    }

    /**
     * 会话校验：用户仍存在、启用中、且密码未变更（密码哈希与登录时一致）。
     */
    public AdminUserDO validateSession(String username, String passwordTag) {
        if (username == null || passwordTag == null) {
            return null;
        }
        AdminUserDO user = adminUserMapper.selectByUsername(username);
        if (user == null || !STATUS_ACTIVE.equals(user.getStatus())) {
            return null;
        }
        return passwordTag.equals(user.getPasswordHash()) ? user : null;
    }

    public AdminUserDO findByUsername(String username) {
        return username == null ? null : adminUserMapper.selectByUsername(username);
    }

    public boolean hasActiveUsers() {
        return adminUserMapper.countActive() > 0;
    }

    // ------------------------------------------------------------------ 账户管理

    public List<AdminUserDO> list() {
        return adminUserMapper.selectAll();
    }

    public AdminUserDO create(String username, String password, String displayName) {
        String name = validateUsername(username);
        if (adminUserMapper.selectByUsername(name) != null) {
            throw new HttpException(HttpStatus.CONFLICT, "用户名已存在: " + name);
        }
        AdminUserDO user = new AdminUserDO(name, PasswordHasher.hash(validatePassword(password)),
                trimToNull(displayName));
        adminUserMapper.insert(user);
        return adminUserMapper.selectById(user.getId());
    }

    public AdminUserDO updateDisplayName(Long id, String displayName) {
        require(id);
        adminUserMapper.updateDisplayName(id, trimToNull(displayName));
        return adminUserMapper.selectById(id);
    }

    public AdminUserDO setStatus(Long id, String status, String currentUsername) {
        AdminUserDO user = require(id);
        if (STATUS_DISABLED.equals(status)) {
            if (user.getUsername().equals(currentUsername)) {
                throw new HttpException(HttpStatus.BAD_REQUEST, "不能停用当前登录账户");
            }
            if (STATUS_ACTIVE.equals(user.getStatus()) && adminUserMapper.countActive() <= 1) {
                throw new HttpException(HttpStatus.BAD_REQUEST, "至少保留一个启用的管理员账户");
            }
        }
        adminUserMapper.updateStatus(id, status);
        return adminUserMapper.selectById(id);
    }

    public void delete(Long id, String currentUsername) {
        AdminUserDO user = require(id);
        if (user.getUsername().equals(currentUsername)) {
            throw new HttpException(HttpStatus.BAD_REQUEST, "不能删除当前登录账户");
        }
        if (STATUS_ACTIVE.equals(user.getStatus()) && adminUserMapper.countActive() <= 1) {
            throw new HttpException(HttpStatus.BAD_REQUEST, "至少保留一个启用的管理员账户");
        }
        adminUserMapper.deleteById(id);
    }

    /**
     * 管理员重置他人密码（无需旧密码）：旧会话因密码哈希变化自动失效。
     */
    public AdminUserDO resetPassword(Long id, String newPassword) {
        require(id);
        adminUserMapper.updatePassword(id, PasswordHasher.hash(validatePassword(newPassword)));
        return adminUserMapper.selectById(id);
    }

    /**
     * 本人改密：校验当前密码后更新哈希。返回的账户携带新密码哈希，
     * 调用方需同步刷新当前会话里的密码标记（其余会话自动失效）。
     */
    public AdminUserDO changePassword(String username, String currentPassword, String newPassword) {
        AdminUserDO user = findByUsername(username);
        if (user == null || !STATUS_ACTIVE.equals(user.getStatus())) {
            throw new HttpException(HttpStatus.UNAUTHORIZED, "未登录或会话已过期");
        }
        if (currentPassword == null || !PasswordHasher.verify(currentPassword, user.getPasswordHash())) {
            throw new HttpException(HttpStatus.BAD_REQUEST, "当前密码不正确");
        }
        String newHash = PasswordHasher.hash(validatePassword(newPassword));
        adminUserMapper.updatePassword(user.getId(), newHash);
        user.setPasswordHash(newHash);
        return user;
    }

    // ------------------------------------------------------------------ 内部

    private AdminUserDO require(Long id) {
        AdminUserDO user = id == null ? null : adminUserMapper.selectById(id);
        if (user == null) {
            throw new HttpException(HttpStatus.NOT_FOUND, "管理员不存在: " + id);
        }
        return user;
    }

    private static String validateUsername(String username) {
        String name = username == null ? "" : username.trim();
        if (name.isEmpty()) {
            throw new HttpException(HttpStatus.BAD_REQUEST, "用户名不能为空");
        }
        if (name.length() > MAX_USERNAME_LENGTH) {
            throw new HttpException(HttpStatus.BAD_REQUEST, "用户名长度不能超过 " + MAX_USERNAME_LENGTH + " 位");
        }
        for (int i = 0; i < name.length(); i++) {
            if (Character.isWhitespace(name.charAt(i))) {
                throw new HttpException(HttpStatus.BAD_REQUEST, "用户名不能包含空白字符");
            }
        }
        return name;
    }

    private static String validatePassword(String password) {
        if (password == null || password.length() < MIN_PASSWORD_LENGTH) {
            throw new HttpException(HttpStatus.BAD_REQUEST, "密码长度至少 " + MIN_PASSWORD_LENGTH + " 位");
        }
        if (password.length() > MAX_PASSWORD_LENGTH) {
            throw new HttpException(HttpStatus.BAD_REQUEST, "密码长度不能超过 " + MAX_PASSWORD_LENGTH + " 位");
        }
        return password;
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String randomPassword() {
        byte[] bytes = new byte[12];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    // ------------------------------------------------------------------ 注入（feat-cloud 装配与测试共用）

    public void setAdminUserMapper(AdminUserMapper adminUserMapper) {
        this.adminUserMapper = adminUserMapper;
    }
}
