package org.slf4j;
public final class LoggerFactory { public static Logger getLogger(String n){ return new Logger(){ public void error(String m,Throwable t){ System.err.println(m); t.printStackTrace(); } public void error(String m,Object... a){System.err.println(m);} public void warn(String m,Object... a){} public void info(String m,Object... a){} }; } }
