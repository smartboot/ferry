/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织特别许可，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.persistence.entity;

import java.time.OffsetDateTime;

/**
 * admin_users 表实体：管理员账户（用户名 + 密码哈希）。
 * <p>
 * 密码只存 {@code PasswordHasher} 生成的不可逆哈希（PBKDF2-HMAC-SHA256 + 随机盐），
 * 接口层永不回显。{@code status} 为 {@code active} / {@code disabled}。
 */
public final class AdminUserDO {
    private Long id;
    private String username;
    private String passwordHash;
    private String displayName;
    private String status;
    private OffsetDateTime createdAt;
    private OffsetDateTime updatedAt;

    public AdminUserDO() {
    }

    public AdminUserDO(String username, String passwordHash, String displayName) {
        this.username = username;
        this.passwordHash = passwordHash;
        this.displayName = displayName;
        this.status = "active";
    }

    // ------------------------------------------------------------------ getters / setters

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }

    public String getUsername() { return username; }
    public void setUsername(String username) { this.username = username; }

    public String getPasswordHash() { return passwordHash; }
    public void setPasswordHash(String passwordHash) { this.passwordHash = passwordHash; }

    public String getDisplayName() { return displayName; }
    public void setDisplayName(String displayName) { this.displayName = displayName; }

    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }

    public OffsetDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(OffsetDateTime createdAt) { this.createdAt = createdAt; }

    public OffsetDateTime getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(OffsetDateTime updatedAt) { this.updatedAt = updatedAt; }
}
