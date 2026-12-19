package org.example.springaitest.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import lombok.RequiredArgsConstructor;
import org.example.springaitest.dto.AdminUserCreateRequest;
import org.example.springaitest.dto.AdminUserUpdateRequest;
import org.example.springaitest.dto.AdminUserVO;
import org.example.springaitest.exception.BaseException;
import org.example.springaitest.mapper.UserAccountMapper;
import org.example.springaitest.pojo.UserAccount;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 管理员对用户的增删改查（服务端用户管理）。
 * 角色：USER / ADMIN；状态：ACTIVE / DISABLED。
 */
@Service
@RequiredArgsConstructor
public class AdminUserService {

    private static final Set<String> ROLES = Set.of("USER", "ADMIN");
    private static final Set<String> STATUSES = Set.of("ACTIVE", "DISABLED");

    private final UserAccountMapper userAccountMapper;
    private final PasswordEncoder passwordEncoder;

    public List<AdminUserVO> list(String keyword) {
        var query = Wrappers.<UserAccount>lambdaQuery();
        if (keyword != null && !keyword.isBlank()) {
            query.like(UserAccount::getUsername, keyword.trim());
        }
        query.orderByAsc(UserAccount::getId);
        return userAccountMapper.selectList(query).stream().map(AdminUserVO::from).toList();
    }

    public AdminUserVO create(AdminUserCreateRequest request) {
        if (request == null) {
            throw new BaseException("请求不能为空");
        }
        String username = validateUsername(request.username());
        String password = validatePassword(request.password(), true);
        String role = normalize(request.role(), "USER", ROLES, "角色只能是 USER 或 ADMIN");
        String status = normalize(request.status(), "ACTIVE", STATUSES, "状态只能是 ACTIVE 或 DISABLED");

        Long exists = userAccountMapper.selectCount(
                Wrappers.<UserAccount>lambdaQuery().eq(UserAccount::getUsername, username));
        if (exists != null && exists > 0) {
            throw new BaseException("用户名已被注册");
        }

        UserAccount account = new UserAccount();
        account.setUsername(username);
        account.setPasswordHash(passwordEncoder.encode(password));
        account.setRole(role);
        account.setStatus(status);
        try {
            userAccountMapper.insert(account);
        } catch (DuplicateKeyException e) {
            throw new BaseException("用户名已被注册");
        }
        return AdminUserVO.from(userAccountMapper.selectById(account.getId()));
    }

    public AdminUserVO update(Long id, AdminUserUpdateRequest request, Long currentUserId) {
        if (request == null) {
            throw new BaseException("请求不能为空");
        }
        UserAccount target = userAccountMapper.selectById(id);
        if (target == null) {
            throw new BaseException("用户不存在");
        }

        String newRole = target.getRole() == null ? "USER" : target.getRole();
        String newStatus = target.getStatus() == null ? "ACTIVE" : target.getStatus();

        if (request.role() != null && !request.role().isBlank()) {
            newRole = normalize(request.role(), newRole, ROLES, "角色只能是 USER 或 ADMIN");
        }
        if (request.status() != null && !request.status().isBlank()) {
            newStatus = normalize(request.status(), newStatus, STATUSES, "状态只能是 ACTIVE 或 DISABLED");
        }

        if (id.equals(currentUserId)
                && (!"ADMIN".equals(newRole) || !"ACTIVE".equals(newStatus))) {
            throw new BaseException("不能禁用或降级当前登录的账号");
        }

        boolean demotingAdmin = "ADMIN".equals(target.getRole())
                && (!"ADMIN".equals(newRole) || !"ACTIVE".equals(newStatus));
        if (demotingAdmin && countActiveAdmins() <= 1) {
            throw new BaseException("至少保留一个可用的管理员账号");
        }

        target.setRole(newRole);
        target.setStatus(newStatus);
        if (request.password() != null && !request.password().isBlank()) {
            String password = validatePassword(request.password(), false);
            target.setPasswordHash(passwordEncoder.encode(password));
        }
        userAccountMapper.updateById(target);
        return AdminUserVO.from(userAccountMapper.selectById(id));
    }

    public void delete(Long id, Long currentUserId) {
        UserAccount target = userAccountMapper.selectById(id);
        if (target == null) {
            throw new BaseException("用户不存在");
        }
        if (id.equals(currentUserId)) {
            throw new BaseException("不能删除当前登录的账号");
        }
        if ("ADMIN".equals(target.getRole()) && countActiveAdmins() <= 1) {
            throw new BaseException("至少保留一个可用的管理员账号");
        }
        userAccountMapper.deleteById(id);
    }

    private long countActiveAdmins() {
        Long count = userAccountMapper.selectCount(
                Wrappers.<UserAccount>lambdaQuery()
                        .eq(UserAccount::getRole, "ADMIN")
                        .eq(UserAccount::getStatus, "ACTIVE"));
        return count == null ? 0 : count;
    }

    private String validateUsername(String username) {
        if (username == null || username.isBlank()) {
            throw new BaseException("用户名不能为空");
        }
        String normalized = username.trim();
        if (normalized.length() < 3 || normalized.length() > 64) {
            throw new BaseException("用户名长度必须为 3 到 64 个字符");
        }
        return normalized;
    }

    private String validatePassword(String password, boolean required) {
        if (!required && (password == null || password.isBlank())) {
            return null;
        }
        if (password == null || password.isBlank() || password.length() < 8) {
            throw new BaseException("密码至少需要 8 个字符");
        }
        return password;
    }

    private String normalize(String value, String fallback, Set<String> allowed, String error) {
        if (value == null || value.isBlank()) {
            return fallback;
        }
        String normalized = value.trim().toUpperCase(Locale.ROOT);
        if (!allowed.contains(normalized)) {
            throw new BaseException(error);
        }
        return normalized;
    }
}
