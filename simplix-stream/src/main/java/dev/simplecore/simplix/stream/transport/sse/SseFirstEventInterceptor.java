package dev.simplecore.simplix.stream.transport.sse;

import jakarta.servlet.DispatcherType;
import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.web.servlet.AsyncHandlerInterceptor;
import org.springframework.web.servlet.DispatcherServlet;

/**
 * Gives up the stream of a connect or reconnect request that failed while Spring MVC wrote the
 * first event of the response.
 * <p>
 * {@link SseStreamController} hands the first event to the emitter and returns; Spring MVC writes
 * it on the same thread when it takes the emitter. A write that fails there (the client is gone,
 * or what the commit of the response triggers throws) ends the request with an exception before
 * the emitter's own callbacks are registered, so nothing else would release the session until it
 * times out.
 */
public class SseFirstEventInterceptor implements AsyncHandlerInterceptor {

    private final ObjectProvider<SseStreamController> controller;

    /**
     * @param controller the SSE controller, when the application has one
     */
    public SseFirstEventInterceptor(ObjectProvider<SseStreamController> controller) {
        this.controller = controller;
    }

    /** The exception was answered by nobody: Spring MVC passes it on. */
    @Override
    public void afterCompletion(HttpServletRequest request, HttpServletResponse response, Object handler,
                                Exception ex) {
        if (ex != null && request.getDispatcherType() == DispatcherType.REQUEST) {
            abandon(request, ex);
        }
    }

    /** The exception was answered by an exception handler of the application: Spring MVC left it on the request. */
    @Override
    public void afterConcurrentHandlingStarted(HttpServletRequest request, HttpServletResponse response,
                                               Object handler) {
        Object answered = request.getAttribute(DispatcherServlet.EXCEPTION_ATTRIBUTE);
        if (answered == null) {
            answered = request.getAttribute(RequestDispatcher.ERROR_EXCEPTION);
        }
        if (answered instanceof Throwable cause) {
            abandon(request, cause);
        }
    }

    private void abandon(HttpServletRequest request, Throwable cause) {
        controller.ifAvailable(sse -> sse.abandonOpening(request, cause));
    }
}
