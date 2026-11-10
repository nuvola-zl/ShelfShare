package com.shelf.common.Interceptor;

import com.shelf.common.context.UserContext;
import feign.RequestInterceptor;
import feign.RequestTemplate;
import org.springframework.stereotype.Component;

@Component
//请求服务间调用的时候，将用户信息设置到请求头中，防止被调用的服务没有用户信息，导致权限问题
public class FeignUserInterceptor implements RequestInterceptor {

    @Override
    public void apply(RequestTemplate template) {
        Long userId = UserContext.getUserId();
        if (userId != null) {
            template.header("X-User-Id", String.valueOf(userId));
        }
        String role = UserContext.getRole();
        if (role != null) {
            template.header("X-User-Role", role);
        }
    }
}