package org.example.springaitest.controller;

import lombok.RequiredArgsConstructor;
import org.example.springaitest.dto.AdminUserCreateRequest;
import org.example.springaitest.dto.AdminUserUpdateRequest;
import org.example.springaitest.dto.AdminUserVO;
import org.example.springaitest.handler.JwtAuthenticationInterceptor;
import org.example.springaitest.result.Result;
import org.example.springaitest.service.AdminUserService;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/**
 * 管理员用户管理接口。只有 role=ADMIN 且 status=ACTIVE 的用户可访问。
 */
@RestController
@RequestMapping("/api/admin/users")
@RequiredArgsConstructor
public class AdminUserController {

    private final AdminUserService adminUserService;

    @GetMapping
    public Result<List<AdminUserVO>> list(@RequestParam(required = false) String keyword) {
        return Result.success(adminUserService.list(keyword));
    }

    @PostMapping
    public Result<AdminUserVO> create(@RequestBody AdminUserCreateRequest request) {
        return Result.success(adminUserService.create(request));
    }

    @PutMapping("/{id}")
    public Result<AdminUserVO> update(
            @PathVariable Long id,
            @RequestBody AdminUserUpdateRequest request,
            @RequestAttribute(JwtAuthenticationInterceptor.USER_ID_ATTRIBUTE) Long currentUserId) {
        return Result.success(adminUserService.update(id, request, currentUserId));
    }

    @DeleteMapping("/{id}")
    public Result<String> delete(
            @PathVariable Long id,
            @RequestAttribute(JwtAuthenticationInterceptor.USER_ID_ATTRIBUTE) Long currentUserId) {
        adminUserService.delete(id, currentUserId);
        return Result.success("删除成功");
    }
}
