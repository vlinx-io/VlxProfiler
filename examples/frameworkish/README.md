# Deep-Framework Profiling Target

Created: 2026-08-25 10:45

Updated: 2026-12-27 16:58

This target verifies one behavior: **after configuring Method Filters, the Call Tree retains only your application code while collapsing framework layers into single nodes.**

## Why Not Use a Real Spring Boot Application

Running a real Spring Boot application pulls in tens of megabytes of dependencies, whereas this test only cares about the **shape** of the call stack: application methods buried beneath many layers of library code spanning several packages. This fixture therefore defines a lightweight set of classes whose package names and method names mirror what Spring, Hibernate, and Jackson produce on a real stack, with a call depth comparable to an actual Spring MVC request. Method Filters operate on package names and call order, so these classes behave identically to the real frameworks.

## Call Chain Shape

```
com.example.shop.ShopApplication.main
└─ org.springframework.boot.SpringApplication.run
   └─ org.springframework.web.servlet.DispatcherServlet.doDispatch
      └─ org.springframework.web.method.InvocableHandlerMethod.invoke
         └─ org.springframework.aop.framework.CglibAopProxy.intercept
            └─ org.springframework.transaction.interceptor.TransactionInterceptor.invoke
               └─ org.hibernate.internal.SessionImpl.doWork
                  └─ com.example.shop.OrderService.settle          ← application code, depth 8
                     ├─ com.example.shop.PriceCalculator.compute   ← CPU hot spot
                     └─ com.fasterxml.jackson.databind.ObjectMapper.writeValue
                        └─ com.example.shop.OrderService.render    ← framework callback into application code
```

Six Spring/Servlet/AOP/Transaction layers plus one Hibernate layer sit between the two application methods. The trailing `writeValue` callback is deliberate: folding should collapse only the framework segment itself and expand again when the framework calls back into application code—otherwise all serialization cost would appear to belong solely to Jackson.

`PriceCalculator.compute` periodically performs orders of magnitude more work than usual (see `PriceCalculator.java`). This is built for the Outliers view: its average duration is fast and its total time does not top the Hot Spots list, yet the slowest invocation is orders of magnitude slower than typical ones.

## How to Run

```bash
export JAVA_HOME=/path/to/jdk-21
"$JAVA_HOME/bin/javac" -d /tmp/fw $(find examples/frameworkish -name '*.java')
"$JAVA_HOME/bin/java" -agentpath:dist/libvlxagent.dylib=cpu=true,sampler=signal,interval=5ms,output=/tmp/fw.vlxsnap \
    -cp /tmp/fw com.example.shop.ShopApplication 12
```

The command-line argument specifies the run duration in seconds (defaults to 8 seconds if omitted).
