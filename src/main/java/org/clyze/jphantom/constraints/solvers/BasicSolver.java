package org.clyze.jphantom.constraints.solvers;

import org.clyze.jphantom.util.*;
import java.util.*;
import org.clyze.jphantom.*;
import org.clyze.jphantom.exc.*;
import org.clyze.jphantom.hier.*;
import org.clyze.jphantom.hier.closure.*;
import org.clyze.jphantom.constraints.*;
import org.jgrapht.*;
import org.objectweb.asm.Type;

public class BasicSolver extends InterfaceSolver<Type,SubtypeConstraint,ClassHierarchy>
    implements Types, TypeConstraintSolver
{
    private boolean initialized = false;
    protected ClassHierarchy hierarchy;
    private ClassHierarchy.Snapshot closure = null;

    ///////////////////// Constructors /////////////////////

    protected BasicSolver(Builder builder) {
        super(builder);
        this.hierarchy = builder.hierarchy;
    }

    ///////////////////// Builder /////////////////////

    public static class Builder
        extends InterfaceSolver.Builder<Type,SubtypeConstraint,ClassHierarchy>
    {
        private ClassHierarchy hierarchy = new IncrementalClassHierarchy();

        public Builder(DirectedGraph<Type,SubtypeConstraint> graph) {
            super(OBJECT, defaultFactory(), graph);
        }

        public Builder() {
            super(OBJECT, defaultFactory(), SubtypeConstraint.factory);
        }

        public Builder hierarchy(ClassHierarchy hierarchy)
        {
            this.hierarchy = hierarchy;
            return this;
        }

        @Override
        public BasicSolver build() {
            return new BasicSolver(this);
        }

        private static Factory<ClassHierarchy> defaultFactory() {
            return new Factory<ClassHierarchy>() {
                @Override public ClassHierarchy create() {
                    return new IncrementalClassHierarchy();
                }
            };
        }
    }

    ///////////////////// Constraints /////////////////////

    @Override
    public void visit(SubtypeConstraint constraint) {
        addConstraintEdge(constraint.subtype, constraint.supertype);
    }

    @Override
    public void visit(IsanInterfaceConstraint constraint)
    {
        try {
            // Mark interface
            markInterface(constraint.type);
        } catch (ConflictingTypeException exc) {
            conflict(constraint);
        }
    }

    @Override
    public void visit(IsaClassConstraint constraint)
    {
        try {
            // Mark class
            markClass(constraint.type);
        } catch (ConflictingTypeException exc) {
            conflict(constraint);
        }
    }

    /**
     * A phantom type that some uses require to be a class and others an
     * interface (libraries compiled against incompatible versions of it).
     * Strict (default): fail. --lenient: keep the first kind, skip this
     * constraint, and report it.
     */
    private void conflict(org.clyze.jphantom.constraints.Constraint constraint) {
        if (!org.clyze.jphantom.Options.V().isLenient())
            throw new InsolvableConstraintException(constraint);
        org.clyze.jphantom.Options.V().recordConflict();
        org.slf4j.LoggerFactory.getLogger(BasicSolver.class)
            .warn("Skipping constraint that contradicts an earlier one: {}", constraint);
    }

    /**
     * A subtype constraint on a present class that its present supertypes
     * contradict (libraries compiled against another version of it). Strict
     * (default): fail. --lenient: skip the constraint and report it.
     */
    private void insolvable(SubtypeConstraint e) {
        if (!org.clyze.jphantom.Options.V().isLenient())
            throw new InsolvableConstraintException(e);
        org.clyze.jphantom.Options.V().recordConflict();
        org.slf4j.LoggerFactory.getLogger(BasicSolver.class)
            .warn("Skipping constraint that the present supertypes contradict: {}", e);
    }

    private void unsatisfied(SubtypeConstraint e) throws UnsatisfiableStateException {
        if (!org.clyze.jphantom.Options.V().isLenient())
            throw new UnsatisfiableStateException();
        insolvable(e);
    }

    /**
     * Marks a type of the present hierarchy (or one of its supertypes) with
     * the kind the hierarchy gives it. A constraint visited earlier may have
     * marked it with the other kind (a library compiled against another
     * version of it). Strict (default): fail. --lenient: report it; a present
     * type keeps its declared kind, a phantom keeps its first marking.
     */
    private void seed(Type t, boolean iface) {
        try {
            if (iface)
                markInterface(t);
            else
                markClass(t);
        } catch (ConflictingTypeException exc) {
            if (!org.clyze.jphantom.Options.V().isLenient())
                throw exc;
            org.clyze.jphantom.Options.V().recordConflict();
            boolean present = hierarchy.contains(t);
            org.slf4j.LoggerFactory.getLogger(BasicSolver.class)
                .warn("Type {} is used as {} but {}", t, iface ? "an interface" : "a class",
                      present ? "declared as the other kind; keeping the declaration" : "was marked as the other kind before; keeping that");
            if (present)
                forceType(t, hierarchy.isInterface(t));
        }
    }

    ///////////////////// Methods /////////////////////

    @Override
    public ClassHierarchy getHierarchy() {
        return hierarchy;
    }

    @Override
    public void setHierarchy(ClassHierarchy hierarchy) {
        this.hierarchy = hierarchy;
    }

    @Override
    public Collection<Constraint> getConstraints() {
        throw new UnsupportedOperationException();
    }

    private BasicSolver initialized()
    {
        // Compute transitive closure
        closure = new CopyingSnapshot(hierarchy);

        // Add class hierarchy as graph edges
        for (Type clazz : hierarchy) {
            // Add interface edges and mark interface vertices
            for (Type iface : hierarchy.getInterfaces(clazz)) {
                addConstraintEdge(clazz, iface);
                seed(iface, true);
            }

            // Mark class and superclass vertices
            seed(clazz, hierarchy.isInterface(clazz));

            Type sc = hierarchy.getSuperclass(clazz);

            if (!clazz.equals(OBJECT)) {
                addConstraintEdge(clazz, sc);
                seed(sc, false);
            } else {
                assert sc == null;
            }
        }
        initialized = true;
        return this;
    }

    @Override
    public BasicSolver solve() throws UnsatisfiableStateException {
        initialized();
        return (BasicSolver) super.solve();
    }

    @Override
    protected void solveClassGraph(DirectedGraph<Type,SubtypeConstraint> graph) 
        throws UnsatisfiableStateException
    {
        if (!initialized)
            throw new IllegalStateException();

        for (Type v : graph.vertexSet()) {
            assert inClasses(v) : v;
            if (hierarchy.contains(v))
                assert !hierarchy.isInterface(v) : v;
        }

        // Add pseudo-edges to enforce correct supertypes
        for (SubtypeConstraint e : new HashSet<>(graph.edgeSet()))
        {
            Type source = graph.getEdgeSource(e);
            final Type target = graph.getEdgeTarget(e);
            List<Type> pseudoSources = new ArrayList<>();

            while (hierarchy.contains(source)) {
                assert !hierarchy.isInterface(source);

                final Type p = hierarchy.getSuperclass(source);

                if (p == null) {
                    assert source.equals(OBJECT);
                    // The whole superclass chain is present and misses the
                    // target: a version mismatch no phantom can repair
                    insolvable(e);
                    graph.removeEdge(e);
                    for (Type ps : pseudoSources)
                        graph.removeEdge(ps, target);
                    break;
                }
 
                assert graph.containsEdge(source, p) : p;

                if (p.equals(target))
                    break;

                if (!graph.containsEdge(p, target))
                    pseudoSources.add(p);
                addConstraintEdge(source = p, target);
            }
        }

        removeIncomparableBounds(graph);

        // Create specialized single inheritance solver
        // that prioritizes direct subclasses
        classSolver = new SingleInheritanceSolver<Type,SubtypeConstraint>(graph, OBJECT)
            {
                private Random rand = new Random(org.clyze.jphantom.Options.V().getSeed());

                @Override
                protected Deque<Type> order(Set<Type> unconstrained, Type parent)
                {
                    Deque<Type> ordered = new LinkedList<>();
                    List<Type> rest = new LinkedList<>();

                    for (Type t : unconstrained)
                        if (hierarchy.contains(t))
                        {
                            Type sc = hierarchy.getSuperclass(t);

                            if (!sc.equals(parent)) {
                                SubtypeConstraint impliedEdge = _graph.getEdgeFactory().
                                    createEdge(t, parent);

                                throw new CrossoverConstraintException(impliedEdge, sc);
                            }
                            ordered.addLast(t);
                        } else {
                            rest.add(t);
                        }

                    // Randomize the remaining nodes order
                    Collections.shuffle(rest, rand);

                    ordered.addAll(rest);
                    return ordered;
                }
            };

        // Las Vegas Style
        while (true) {
            try {
                classSolver.solve();
                break;
            } catch (CrossoverConstraintException exc) {
                continue;
            }
        }
    }

    /**
     * A phantom class's superclass is one class, so the present classes it must
     * extend (directly, or through other phantoms) lie on one superclass chain
     * of the present hierarchy. Constraints that place a phantom below two
     * present classes neither of which extends the other (seen: a phantom
     * groovy.lang.Reference below both java.lang.String and java.lang.Class)
     * have no solution, whatever order the class solver tries: they are
     * insolvable (strict: fail; --lenient: report and skip). The constraints
     * skipped are the out-edges of the phantom where two such bounds meet,
     * the ones that lead to a bound incomparable with another; phantoms below it
     * keep theirs.
     */
    private void removeIncomparableBounds(DirectedGraph<Type,SubtypeConstraint> graph)
    {
        while (true) {
            Map<Type,Set<Type>> bounds = new HashMap<>();
            for (Type v : graph.vertexSet())
                presentBounds(graph, v, bounds, new HashSet<Type>());

            List<Type> conflicted = new ArrayList<>(), origins = new ArrayList<>();
            for (Type v : graph.vertexSet()) {
                if (hierarchy.contains(v) || isChain(bounds.get(v)))
                    continue;
                conflicted.add(v);
                // Where the conflict arises: no phantom above v has one already
                boolean origin = true;
                for (SubtypeConstraint e : graph.outgoingEdgesOf(v)) {
                    Type t = graph.getEdgeTarget(e);
                    if (!hierarchy.contains(t) && !isChain(bounds.get(t)))
                        origin = false;
                }
                if (origin)
                    origins.add(v);
            }
            if (conflicted.isEmpty())
                return;
            // Conflicted phantoms on a cycle have no origin: cut at each of them
            if (origins.isEmpty())
                origins = conflicted;

            List<SubtypeConstraint> skip = new ArrayList<>();
            for (Type v : origins) {
                Set<Type> all = bounds.get(v);
                for (SubtypeConstraint e : graph.outgoingEdgesOf(v))
                    for (Type b : bounds.get(graph.getEdgeTarget(e)))
                        if (!comparableWithAll(b, all)) {
                            skip.add(e);
                            break;
                        }
            }
            for (SubtypeConstraint e : skip) {
                insolvable(e);
                graph.removeEdge(e);
            }
        }
    }

    // The present classes v must extend, through phantoms (v itself if present).
    private Set<Type> presentBounds(DirectedGraph<Type,SubtypeConstraint> graph, Type v,
                                    Map<Type,Set<Type>> memo, Set<Type> visiting)
    {
        Set<Type> result = memo.get(v);
        if (result != null)
            return result;
        result = new HashSet<>();
        if (hierarchy.contains(v)) {
            result.add(v);
        } else if (visiting.add(v)) {
            for (SubtypeConstraint e : graph.outgoingEdgesOf(v))
                result.addAll(presentBounds(graph, graph.getEdgeTarget(e), memo, visiting));
            visiting.remove(v);
        }
        memo.put(v, result);
        return result;
    }

    private boolean isChain(Set<Type> types) {
        for (Type a : types)
            if (!comparableWithAll(a, types))
                return false;
        return true;
    }

    private boolean comparableWithAll(Type a, Set<Type> types) {
        for (Type b : types)
            if (!extendsOrEquals(a, b) && !extendsOrEquals(b, a))
                return false;
        return true;
    }

    // a is b or a (present) has b in its superclass chain
    private boolean extendsOrEquals(Type a, Type b) {
        for (Type t = a; t != null; t = hierarchy.contains(t) ? hierarchy.getSuperclass(t) : null)
            if (t.equals(b))
                return true;
        return false;
    }

    @Override
    protected void solveInterfaceGraph(DirectedGraph<Type,SubtypeConstraint> graph)
        throws UnsatisfiableStateException
    {
        if (!initialized)
            throw new IllegalStateException();

        Set<SubtypeConstraint> fixedSource = new HashSet<>();
        Map<Type,List<Type>> domains = new HashMap<>();

        for (SubtypeConstraint e : new HashSet<>(graph.edgeSet()))
        {
            Type source = graph.getEdgeSource(e);
            Type target = graph.getEdgeTarget(e);

            // Skip phantom-source edges
            if (!hierarchy.contains(source))
                continue;

            // Leave direct edges
            if (hierarchy.getInterfaces(source).contains(target))
                continue;

            try {
                // Check if edge is already satisfied
                if (!closure.isSubtypeOf(source, target)) {
                    // All supertypes of the source are known and miss the target
                    unsatisfied(e);
                    graph.removeEdge(source, target);
                    continue;
                }

                // Remove transitively satisfied path-edge
                graph.removeEdge(source, target);
            } catch (IncompleteSupertypesException ign) {
                // Add path-edge since it can be satisfied eventually
                fixedSource.add(e);

                // Compute Projections
                try {
                    // Must include all supertypes, including classes
                    closure.getAllSupertypes(source);

                    // No phantom projections => insolvable constraint
                    insolvable(e);
                    fixedSource.remove(e);
                    graph.removeEdge(source, target);
                    continue;

                } catch (IncompleteSupertypesException exc) {
                    List<Type> projections = new ArrayList<>();
                    
                    assert !exc.getSupertypes().isEmpty();

                    for (Type t : exc.getSupertypes())
                        if (!hierarchy.contains(t))
                            projections.add(t);

                    // Phantom superclass might be missing, if no other interface
                    // constraints were associated with it.
                    // We can just add the relevant vertex into the iface-graph.
                    for (Type t : projections)
                        if (!graph.containsVertex(t)) {
                            graph.addVertex(t);
                            break;
                        }

                    for (Type t : projections)
                        assert graph.containsVertex(t) : t;
                    
                    domains.put(source, projections);
                }
            }
        }

        ifaceSolver = new LayeringSolver<Type,SubtypeConstraint>(graph, fixedSource, domains, minimize) {
            @Override 
            protected boolean removableEdge(Type source, Type target)
            {
                if (hierarchy.contains(source) && 
                    hierarchy.getInterfaces(source).contains(target))
                    return false;
                return super.removableEdge(source, target);
            }
        }.solve();
        
        // ifaceSolver = new RecursiveSolver(graph, minimize).solve();
    }

    /////////////////////// Solution Synthesis ///////////////////////

    protected void synthesize()
    {
        Map<Type,Type> classSolution = classSolver.getSolution();
        Map<Type,List<Type>> ifaceSolution = ifaceSolver.getSolution();

        // Add interface graph to output
        for (Map.Entry<Type,List<Type>> entry : ifaceSolution.entrySet())
        {
            Type v = entry.getKey();
            Type[] ifaces = entry.getValue().toArray(new Type[0]);

            if (inClasses(v)) {
                assert classSolution.containsKey(v);
                solution.addClass(v, classSolution.get(v), ifaces);
            } else {
                assert !classSolution.containsKey(v);
                solution.addInterface(v, ifaces);
            }
        }

        // Add remaining classes to output
        for (Map.Entry<Type,Type> entry : classSolution.entrySet()) {
            Type v = entry.getKey();
            Type sc = entry.getValue();

            if (solution.contains(v)) {
                assert solution.getSuperclass(v).equals(sc);
                continue;
            }
            solution.addClass(v, sc, new Type[0]);
        }

        // Make solution immutable
        solution = new UnmodifiableClassHierarchy(solution);

        // Validate Solution
        validateSolution();
    }

    /////////////////////// Validation ///////////////////////

    private void validateSolution()
    {
        // Sanity check: sound w.r.t the given hierarchy

        for (Type c : hierarchy)
        {
            Type sc1 = solution.getSuperclass(c);
            Type sc2 = hierarchy.getSuperclass(c);
            
            Set<Type> ifaces1 = solution.getInterfaces(c);
            Set<Type> ifaces2 = hierarchy.getInterfaces(c);

            assert sc1 == sc2 || sc1.equals(sc2) : c;
            assert ifaces1.equals(ifaces2) : c;
        }

        // Sanity check: complete hierarchy (no types missing)

        assert ClassHierarchies.unknownTypes(solution).isEmpty();
    }

    ///////////////////// Nested Classes /////////////////////

    public class CrossoverConstraintException extends InsolvableConstraintException
    {
        protected static final long serialVersionUID = 8467345638453745L;
        private final Type root;

        private CrossoverConstraintException(SubtypeConstraint constraint, Type root)
        {
            super(constraint);
            this.root = root;
        }

        public ClassHierarchy getHierarchy() { return hierarchy; }
        public Type getRoot() { return root; }
    }

    private class RecursiveSolver extends MultipleInheritanceSolver<Type,SubtypeConstraint>
    {
        private final Map<Type,List<Type>> domains = new HashMap<>();
        private Queue<Pair<Type,Type>> constraints;

        RecursiveSolver(DirectedGraph<Type,SubtypeConstraint> graph, boolean minimize)
        { super(graph, minimize); }


        @Override
        public void addConstraintEdge(Type source, Type target) {
            throw new UnsupportedOperationException();
        }

        private List<Type> domainOf(Type source) {
            if (!domains.containsKey(source)) {
                try {
                    closure.getAllSupertypes(source);
                    domains.put(source, Collections.<Type>emptyList());
                } catch (IncompleteSupertypesException exc) {
                    List<Type> domain = new ArrayList<>();

                    for (Type t : exc.getSupertypes())
                        if (!hierarchy.contains(t))
                            domain.add(t);

                    assert !domain.isEmpty();
                    domains.put(source, domain);
                } 
            }
            return domains.get(source);
        }

        @Override
        protected void solve(DirectedGraph<Type,SubtypeConstraint> graph) 
            throws UnsatisfiableStateException
        {
            // Remove constraints from fixed source vertices

            constraints = new LinkedList<>();

            for (SubtypeConstraint e : new HashSet<>(graph.edgeSet()))
            {
                Type source = graph.getEdgeSource(e);
                Type target = graph.getEdgeTarget(e);

                // Skip phantom-source edges
                if (!hierarchy.contains(source))
                    continue;

                // Leave direct edges
                if (hierarchy.getInterfaces(source).contains(target))
                    continue;

                // Remove edge
                graph.removeEdge(source, target);

                // Check if edge is already satisfied
                try {
                    if (!closure.isSubtypeOf(source, target))
                        unsatisfied(e);
                } catch (IncompleteSupertypesException ign) {
                    // Add constraint since it can be satisfied eventually
                    constraints.add(new Pair<>(source, target));
                }
            }

            if (!solveAux(graph))
                throw new UnsatisfiableStateException();
        }

        private boolean solveAux(DirectedGraph<Type,SubtypeConstraint> graph)
        {
            // Base Case

            if (constraints.isEmpty()) {
                try {
                    solution = 
                        new MultipleInheritanceSolver<Type,SubtypeConstraint>(
                            graph, minimize) {
                        
                            @Override 
                            protected boolean removableEdge(Type source, Type target)
                            {
                                if (hierarchy.contains(source) && 
                                    hierarchy.getInterfaces(source).contains(target))
                                    return false;
                                return super.removableEdge(source, target);
                            }
                        }.solve().getSolution();
                } catch (UnsatisfiableStateException exc) {
                    return false;
                }
                return true;
            }

            // Recursive Case

            Pair<Type,Type> edge = constraints.poll();
            Type source = edge.fst, target = edge.snd;
            List<Type> domain = domainOf(source);
            
            // Try every value in the domain
            for (Type t : domain) {
                if (!graph.containsVertex(t))
                    graph.addVertex(t);
                graph.addEdge(t, target);             
                if (solveAux(graph)) { return true; }
                graph.removeEdge(t, target);
            }

            return false;
        }
    }
}
