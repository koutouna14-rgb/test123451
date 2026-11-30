package org.slf4j;
public interface Logger { void error(String m, Throwable t); void error(String m, Object... a); void warn(String m, Object... a); void info(String m, Object... a); }
