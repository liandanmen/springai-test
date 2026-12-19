package org.example.springaitest.pojo;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.io.Serializable;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class UserLogin implements Serializable {

    private Long id;
    private String username;
    private String token;
    /** 角色：USER / ADMIN，安卓端据此显示用户管理入口 */
    private String role;
}
