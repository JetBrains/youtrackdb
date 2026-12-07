/*
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */
package org.apache.tinkerpop.gremlin.process.traversal.step.map;

import org.apache.tinkerpop.gremlin.process.traversal.Traversal;
import org.apache.tinkerpop.gremlin.process.traversal.lambda.ConstantTraversal;
import org.apache.tinkerpop.gremlin.process.traversal.step.GValue;
import org.apache.tinkerpop.gremlin.structure.Edge;

public class AddEdgeStartStepPlaceholder extends AbstractAddEdgeStepPlaceholder<Edge> {

    public AddEdgeStartStepPlaceholder(final Traversal.Admin traversal, final String edgeLabel) {
        super(traversal, edgeLabel == null ? Edge.DEFAULT_LABEL : edgeLabel);
    }

    public AddEdgeStartStepPlaceholder(final Traversal.Admin traversal, final GValue<String> edgeLabel) {
        super(traversal, edgeLabel == null || edgeLabel.isNull() ? GValue.of(Edge.DEFAULT_LABEL) : edgeLabel);
    }

    public AddEdgeStartStepPlaceholder(final Traversal.Admin traversal, final Traversal.Admin<?,String> edgeLabelTraversal) {
        super(traversal, edgeLabelTraversal == null ?
                new ConstantTraversal<>(Edge.DEFAULT_LABEL) :
                (Traversal.Admin<Edge, String>) edgeLabelTraversal);
    }

    @Override
    public void reduce() {
        if (getClass() != AddEdgeStartStepPlaceholder.class) {
            super.reduce();
            return;
        }
        this.<AddEdgeStartStep>reduceEdge(
                (label, values, admission) -> new AddEdgeStartStep(traversal, label, values, admission),
                AddEdgeStartStep::configureEndpoints);
    }

    @Override
    public AddEdgeStartStep asConcreteStep() {
        final var concreteFrom = concreteEndpoint(from);
        final var concreteTo = concreteEndpoint(to);
        return this.<AddEdgeStartStep>convert(false,
                (label, values, admission) -> new AddEdgeStartStep(traversal, label, values, admission),
                (step, admission) -> step.configureEndpoints(admission, concreteFrom, concreteTo),
                concreteFrom, concreteTo);
    }
}
