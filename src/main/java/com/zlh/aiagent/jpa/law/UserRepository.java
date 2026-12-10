package com.zlh.aiagent.jpa.law;

import com.zlh.aiagent.data.entity.law.User;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

@Repository
public interface UserRepository extends JpaRepository<User, Long> {

    // ==================== 1. 基础查询 ====================

    /** 按用户名查（登录用，用户名唯一） */
    Optional<User> findByUsername(String username);

    /** 按 id + 租户查（管理操作防跨租户） */
    Optional<User> findByIdAndTenantId(Long id, String tenantId);

    /** 判断用户名是否存在（注册时用） */
    boolean existsByUsername(String username);

    /** 按租户 ID 查所有用户 */
    List<User> findByTenantId(String tenantId);

    /** 按角色查（ADMIN / LAWYER） */
    List<User> findByRole(String role);

    /** 按租户 + 角色查 */
    List<User> findByTenantIdAndRole(String tenantId, String role);

    /** 按显示名模糊查 */
    List<User> findByDisplayNameContaining(String displayName);

    // ==================== 2. 分页查询 ====================

    /** 按租户分页（管理后台用） */
    Page<User> findByTenantId(String tenantId, Pageable pageable);

    /** 按角色分页 */
    Page<User> findByRole(String role, Pageable pageable);

    /** 按用户名模糊分页 */
    Page<User> findByUsernameContaining(String username, Pageable pageable);

    /** 按创建时间倒序分页 */
    Page<User> findAllByOrderByCreatedAtDesc(Pageable pageable);

    // ==================== 3. 统计 ====================

    /** 统计某租户下的用户数 */
    long countByTenantId(String tenantId);

    /** 统计某角色的人数 */
    long countByRole(String role);

    /** 统计某时间段注册的用户数 */
    long countByCreatedAtBetween(LocalDateTime start, LocalDateTime end);

    /** 查询所有租户 ID（去重） */
    @Query("SELECT DISTINCT u.tenantId FROM User u WHERE u.tenantId IS NOT NULL")
    List<String> findAllTenantIds();

    // ==================== 4. 维护操作 ====================

    /** 按用户名删除（管理后台用） */
    @Transactional
    @Modifying
    void deleteByUsername(String username);

    /** 修改密码（传 BCrypt 密文） */
    @Transactional
    @Modifying
    @Query("UPDATE User u SET u.password = :password WHERE u.id = :id")
    int updatePassword(@Param("id") Long id, @Param("password") String password);

    /** 修改角色 */
    @Transactional
    @Modifying
    @Query("UPDATE User u SET u.role = :role WHERE u.id = :id")
    int updateRole(@Param("id") Long id, @Param("role") String role);

    /** 修改显示名 */
    @Transactional
    @Modifying
    @Query("UPDATE User u SET u.displayName = :displayName WHERE u.id = :id")
    int updateDisplayName(@Param("id") Long id, @Param("displayName") String displayName);
}