package org.example.springaitest.config;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.example.springaitest.mapper.UserAccountMapper;
import org.example.springaitest.pojo.UserAccount;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

/**
 * 首次启动时创建初始管理员账号，供服务端用户管理使用。
 * 账号密码可在 application.yaml 的 app.admin.* 或环境变量 ADMIN_USERNAME / ADMIN_PASSWORD 覆盖。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AdminBootstrap implements ApplicationRunner {

    private final UserAccountMapper userAccountMapper;
    private final PasswordEncoder passwordEncoder;

    @Value("${app.admin.username:admin}")
    private String adminUsername;

    @Value("${app.admin.password:Admin@123456}")
    private String adminPassword;

    @Override
    public void run(ApplicationArguments args) {
        String username = adminUsername.trim();
        UserAccount existing = userAccountMapper.selectOne(
                Wrappers.<UserAccount>lambdaQuery().eq(UserAccount::getUsername, username));
        if (existing != null) {
            if (!"ADMIN".equals(existing.getRole())) {
                existing.setRole("ADMIN");
                existing.setStatus("ACTIVE");
                userAccountMapper.updateById(existing);
                log.info("已将现有账号 {} 提升为管理员", username);
            }
            return;
        }
        UserAccount admin = new UserAccount();
        admin.setUsername(username);
        admin.setPasswordHash(passwordEncoder.encode(adminPassword));
        admin.setRole("ADMIN");
        admin.setStatus("ACTIVE");
        userAccountMapper.insert(admin);
        log.info("已创建初始管理员账号 username={}，请尽快修改默认密码", username);
    }
}
