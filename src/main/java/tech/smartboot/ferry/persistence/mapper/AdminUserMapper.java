/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织特别许可，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.persistence.mapper;

import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;
import tech.smartboot.ferry.persistence.entity.AdminUserDO;

import java.util.List;

/**
 * admin_users CRUD：管理员账户（用户名 + 密码哈希）。
 */
@Mapper
public interface AdminUserMapper {

    String COLS = "id, username, password_hash, display_name, status, created_at, updated_at";

    @Insert("INSERT INTO admin_users (username, password_hash, display_name, status) "
            + "VALUES (#{username}, #{passwordHash}, #{displayName}, #{status})")
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insert(AdminUserDO user);

    @Select("SELECT " + COLS + " FROM admin_users WHERE id = #{id}")
    AdminUserDO selectById(@Param("id") Long id);

    @Select("SELECT " + COLS + " FROM admin_users WHERE username = #{username}")
    AdminUserDO selectByUsername(@Param("username") String username);

    @Select("SELECT " + COLS + " FROM admin_users ORDER BY id")
    List<AdminUserDO> selectAll();

    @Update("UPDATE admin_users SET display_name = #{displayName}, updated_at = now() WHERE id = #{id}")
    int updateDisplayName(@Param("id") Long id, @Param("displayName") String displayName);

    @Update("UPDATE admin_users SET status = #{status}, updated_at = now() WHERE id = #{id}")
    int updateStatus(@Param("id") Long id, @Param("status") String status);

    @Update("UPDATE admin_users SET password_hash = #{passwordHash}, updated_at = now() WHERE id = #{id}")
    int updatePassword(@Param("id") Long id, @Param("passwordHash") String passwordHash);

    @Delete("DELETE FROM admin_users WHERE id = #{id}")
    int deleteById(@Param("id") Long id);

    @Select("SELECT COUNT(*) FROM admin_users")
    int count();

    @Select("SELECT COUNT(*) FROM admin_users WHERE status = 'active'")
    int countActive();
}
