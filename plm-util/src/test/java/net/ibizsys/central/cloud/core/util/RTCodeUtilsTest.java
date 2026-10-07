package net.ibizsys.central.cloud.core.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.lang.reflect.Proxy;

import net.ibizsys.central.ISystemRuntime;
import net.ibizsys.central.ISystemRuntimeContext;
import org.junit.jupiter.api.Test;

class RTCodeUtilsTest {

    @Test
    void constructorRejectsMissingRuntimeContext() {
        assertThrows(IllegalArgumentException.class, () -> new RTCodeUtils(null));
    }

    @Test
    void exposesConfiguredRuntimeContext() {
        ISystemRuntime runtime = (ISystemRuntime) Proxy.newProxyInstance(
            ISystemRuntime.class.getClassLoader(),
            new Class<?>[]{ISystemRuntime.class},
            RTCodeUtilsTest::handleObjectMethod);
        ISystemRuntimeContext context = (ISystemRuntimeContext) Proxy.newProxyInstance(
            ISystemRuntimeContext.class.getClassLoader(),
            new Class<?>[]{ISystemRuntimeContext.class},
            (proxy, method, args) -> "getSystemRuntime".equals(method.getName())
                ? runtime
                : handleObjectMethod(proxy, method, args));

        RTCodeUtils utils = new RTCodeUtils(context);

        assertNotNull(utils.getSystemRuntime());
        assertEquals(runtime, utils.getSystemRuntime());
    }

    @Test
    void usesUpperCamelCaseForGeneratedCodeNames() {
        ISystemRuntimeContext context = (ISystemRuntimeContext) Proxy.newProxyInstance(
            ISystemRuntimeContext.class.getClassLoader(),
            new Class<?>[]{ISystemRuntimeContext.class},
            RTCodeUtilsTest::handleObjectMethod);

        assertEquals(com.google.common.base.CaseFormat.UPPER_CAMEL,
            new RTCodeUtils(context).getCodeNameCaseFormat());
    }

    private static Object handleObjectMethod(Object proxy, java.lang.reflect.Method method, Object[] args) {
        if ("equals".equals(method.getName())) {
            return proxy == args[0];
        }
        if ("hashCode".equals(method.getName())) {
            return System.identityHashCode(proxy);
        }
        if ("toString".equals(method.getName())) {
            return proxy.getClass().getInterfaces()[0].getSimpleName() + " proxy";
        }
        return null;
    }
}
