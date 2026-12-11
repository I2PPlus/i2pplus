/*
 * ====================================================================
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *   http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 * ====================================================================
 *
 * This software consists of voluntary contributions made by many
 * individuals on behalf of the Apache Software Foundation.  For more
 * information on the Apache Software Foundation, please see
 * <http://www.apache.org/>.
 *
 */
package net.i2p.apache.http.conn.util;

import java.util.Collections;
import java.util.List;
import net.i2p.apache.http.util.Args;

/**
 * <p>Public suffix is a set of DNS names or wildcards concatenated with dots. It represents
 * the part of a domain name which is not under the control of the individual registrant
 * <p>
 * An up-to-date list of suffixes can be obtained from
 * <a href="https://publicsuffix.org/">publicsuffix.org</a>.
 *
 * @since 4.4
 */
public final class PublicSuffixList {

    /** <p>The suffix rules. */
    private final List<String> rules;
    /** <p>Rules that override a matching rule. */
    private final List<String> exceptions;

    /**
     * <p>Wraps the supplied rules and exceptions as unmodifiable lists.
     * @param rules the domain suffix rules, must not be null
     * @param exceptions the exception rules, must not be null
     */
    public PublicSuffixList(final List<String> rules, final List<String> exceptions) {
        this.rules = Collections.unmodifiableList(Args.notNull(rules, "Domain suffix rules"));
        this.exceptions = Collections.unmodifiableList(Args.notNull(exceptions, "Domain suffix exceptions"));
    }

    /**
     * <p>Return the suffix rules.
     * @return the unmodifiable list of domain suffix rules given to the constructor
     */
    public List<String> getRules() {
        return rules;
    }

    /**
     * <p>Return the exception rules.
     * @return the unmodifiable list of exception rules given to the constructor
     */
    public List<String> getExceptions() {
        return exceptions;
    }

}
