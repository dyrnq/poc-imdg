package com.poc.imdg.api;

/** How the POC talks to the grid. */
public enum Mode {
    /** The application is a cluster member (library inside the JVM). */
    EMBEDDED,
    /** The application is a thin client of a separately deployed cluster. */
    CLIENT
}
