# Java refactoring tools for the IntelliJ MCP router

Applies to fork version 1.2.1, with one read-only locator and 23 Git-aware write tools. Search this file for the exact tool name when preparing a call.

## Call through the router

Call `mcp__idea__execute_tool` with two outer arguments: `projectPath` is the absolute root of the open worktree, and `command` is a string starting with the bare Java tool name. Put each tool argument inside that string as `--parameter value`. Supply the relative Java file as `--pathInProject`. For every write, also supply `--checkoutPath` with the same absolute root as the outer `projectPath`.

**Read-only readiness checks.** Use the same absolute `projectPath` for both calls.

1. Look up a declaration you can verify in the checkout, as in the example below. Check that the returned file, name and line match the source. If IntelliJ reports that the path does not correspond to an open project, report that exact path. The probe file is just a connectivity check.
2. Call the router with `command` set to `java_rename` alone. The expected reply is “Missing required parameters” and its list includes `checkoutPath`. The older plugin can pass the lookup while returning “Tool 'java_rename' not found” on this check. Report a missing tool or missing guard parameter before edits.

**Lookup example.** Substitute the actual open root, path and symbol.

```json
{
  "projectPath": "/work/orders",
  "command": "java_locate_symbol --pathInProject src/main/java/example/Invoice.java --symbolName Invoice --kindFilter class"
}
```

**Write example.** If this lookup returned the class name at line 8, columns 14–21, and the plan calls for renaming it to `CustomerInvoice`, the call would be:

```json
{
  "projectPath": "/work/orders",
  "command": "java_rename --pathInProject src/main/java/example/Invoice.java --startLine 8 --startColumn 14 --endLine 8 --endColumn 21 --newName CustomerInvoice --checkoutPath /work/orders"
}
```

- Coordinates are 1-based. Ranges include the start and exclude the end. Use a fresh locator result for declaration names. For expressions and statements, read the current file and select the source span.
- Inside `command`, quote paths and expressions containing spaces, for example `--defaultCallSiteExpression 'new Policy()'`. Pass booleans as `true` or `false`. Each list is one JSON array argument, for example `--memberStartLines '[12,30]'` or `--extractedMethods '["fee","tax"]'`. In an outer JSON string, encode the inner double quotes as `\"`. Supply parallel lists in the same member order.
- Each entry lists the exact inner argument names and types. Required flags must be supplied, including required booleans when false and required lists when empty. Optional flags show their defaults. Omit an optional flag to use its default.

## Verify a write receipt

For a successful write, match `worktreePath` to the selected root. The native `gitCommitSha` has the pre-call HEAD as its sole parent, the invoked tool's `Refactoring-Tool` trailer, and exactly the files in `changedPaths`. The plugin runs `./gradlew format` from the root of a trusted Gradle checkout with a tracked wrapper. If it produces a diff, `formatCommitSha` is the native commit's direct child, has the `gradle_format` trailer, and contains exactly `formattedPaths`. Both are tool-assisted commits. HEAD must equal the last reported SHA and the checkout must be clean. A native no-op leaves HEAD unchanged.

Run these checks for each returned commit, setting `sha` to the commit being inspected. Compare path sets with rename detection disabled so both sides of a file move are included.

```sh
git show -s --format='%P%n%(trailers:key=Refactoring-Tool,valueonly)' "$sha"
git diff --name-only --no-renames -z "$sha^" "$sha" --
git rev-parse HEAD
git status --porcelain --untracked-files=all
```

## Locate and rename

### java_locate_symbol

Read-only. Finds every declaration of `symbolName` in the file. `kindFilter` accepts `class`, `method`, `field`, `parameter`, or `local`. Select the intended candidate using its kind, containing class and position.

- **Required** `pathInProject: string`, `symbolName: string`
- **Optional** `kindFilter: string = null`

### java_rename

Select the exact class, method, field, parameter or local declaration name. IntelliJ updates Java references and renames a matching class file when applicable.

- **Required** `pathInProject: string`, `startLine: int`, `startColumn: int`, `endLine: int`, `endColumn: int`, `newName: string`, `checkoutPath: string`

## Extract, introduce and inline

### java_extract_method

Keep null checks visible to the caller when later code relies on them. In `x == null || x.status() != ACTIVE`, select only `x.status() != ACTIVE`. If a clean refusal supplies `suggestedRange`, verify the smaller expression and method name, then retry Extract Method on the unchanged revision. Check the helper's nullability and run the project's nullness checks.

For a CPD match, inspect the enclosing statements at each occurrence. When the shared calculation starts partway through a chain, try [Introduce Variable](#java_introduce_variable) on the caller-specific expression first. This can leave the entire calculation as contiguous statements for Extract Method while keeping different database loads and saves in their callers. Check how many occurrences the native edit changed. Inspect the generated helper's indentation and parameters, including copied endpoint annotations such as `@RequestBody`.

Select one expression or a contiguous statement block. Give the extracted method a lower-camel-case Java name. If the selection occupies whole lines, inspect the numbered source and run `python3 <skill-directory>/scripts/statement_range.py <file> <first-line> <last-line>` on that revision. It prints the four range flags, counting tabs as one and supplementary Unicode characters as two UTF-16 units. Check that the selected lines contain exactly the intended statements, including any comments. For a partial-line selection, compute the columns from the exact substring. After an explicit pre-edit `INVALID_RANGE`, verify unchanged HEAD and a clean checkout before correcting the coordinates.

- **Required** `pathInProject: string`, `startLine: int`, `startColumn: int`, `endLine: int`, `endColumn: int`, `methodName: string`, `checkoutPath: string`

### java_introduce_variable

Select the exact expression to replace with a local variable. Read `actualVariableName` from the result because IntelliJ may make the name unique.

- **Required** `pathInProject: string`, `startLine: int`, `startColumn: int`, `endLine: int`, `endColumn: int`, `preferredVariableName: string`, `checkoutPath: string`

### java_introduce_constant

Select one expression. The default destination is the nearest containing class. Specify its qualified name or an enclosing class’s qualified name to choose the destination explicitly.

- **Required** `pathInProject: string`, `startLine: int`, `startColumn: int`, `endLine: int`, `endColumn: int`, `preferredName: string`, `checkoutPath: string`
- **Optional** `targetClassQualifiedName: string = null`

### java_introduce_field

Select one expression to initialize a private final instance field. The default destination is the nearest containing class. An enclosing class can be selected by qualified name.

- **Required** `pathInProject: string`, `startLine: int`, `startColumn: int`, `endLine: int`, `endColumn: int`, `preferredName: string`, `checkoutPath: string`
- **Optional** `targetClassQualifiedName: string = null`

### java_inline_variable

Put `line` and `column` on the local variable declaration name or a resolved reference. Inlines all supported reads and removes the declaration.

- **Required** `pathInProject: string`, `line: int`, `column: int`, `checkoutPath: string`

### java_inline_method

Select the exact method declaration name. Inlines supported direct calls and removes the declaration. Check callers before choosing this operation.

- **Required** `pathInProject: string`, `methodStartLine: int`, `methodStartColumn: int`, `methodEndLine: int`, `methodEndColumn: int`, `checkoutPath: string`

## Move and delegate

### java_move_class

Select the exact declaration name. IntelliJ updates resolved Java usages.

- **Top-level class.** Set `targetPackage` to a different dotted package. Omit both optional arguments.
- **Nested type.** For a class, record or enum directly inside a top-level type, set `targetPackage` to its current package to move it to its own file. Optionally supply `newClassName`. Check callers, access to private members and references to the old binary name (`Outer$Inner`).
- **Non-static inner class.** Also supply `outerParameterName` for the enclosing instance. IntelliJ passes it as the first constructor argument and stores it in a field. Check initialization order and the receiver at each construction site. If the field is unused, check for side effects and null checks in the original receiver expression before considering cleanup. Omit this flag for static types.

Before crossing a package boundary, inspect package-private collaborators and tests on both sides. A move that requires exposing internal members or creates a dependency cycle is a reason to reconsider the destination. The processor skips text searches in comments and non-Java files. Search for uses of the old fully qualified name in resources and configuration, and check package-based rules such as Spring component scanning or pointcuts when they apply. Moving a published class also changes the name used by external clients.

- **Required** `pathInProject: string`, `classStartLine: int`, `classStartColumn: int`, `classEndLine: int`, `classEndColumn: int`, `targetPackage: string`, `checkoutPath: string`
- **Optional** `newClassName: string = null`, `outerParameterName: string = null` (required for non-static inner classes)

### java_move_instance_method

Select the method declaration name and an existing parameter whose type is the destination class. Creating an empty target class alone gives the tool no receiver. If IntelliJ reports a private dependency, inspect the named member before changing its accessibility. Check rewritten calls when the original receiver or the new receiver is an expression with side effects. IntelliJ can change their evaluation order. `newVisibility` controls the moved method and accepts `public`, `protected`, `private`, or the empty string (`--newVisibility ''`) for package-local access.

- **Required** `pathInProject: string`, `methodStartLine: int`, `methodStartColumn: int`, `methodEndLine: int`, `methodEndColumn: int`, `targetStartLine: int`, `targetStartColumn: int`, `targetEndLine: int`, `targetEndColumn: int`, `newVisibility: string`, `checkoutPath: string`

### java_extract_delegate

Select the class declaration name and uniquely named fields and methods from that class. Supply both lists with at least one member overall. `extractInnerClass` chooses between a nested class and a separate class in the same package. When an existing method owns a Spring transaction or exposes a public API, check where callers enter afterward. The processor can introduce getters, leave forwarding methods that call inaccessible members, omit static imports, or move direct record-field reads outside their enclosing class. Compile the resulting checkout before the next edit.

For an unresolved name in the new file, look up its declaration in the pre-extraction revision. Restore the matching explicit import or qualify that reference in a separate manual commit. When imports with the same simple name compete, qualification preserves the intended owner at the use site. Optimize Imports can tidy the result after the references resolve.

- **Required** `pathInProject: string`, `classStartLine: int`, `classStartColumn: int`, `classEndLine: int`, `classEndColumn: int`, `extractedFields: string[]`, `extractedMethods: string[]`, `newClassName: string`, `extractInnerClass: bool`, `checkoutPath: string`

### java_replace_inheritance_with_delegation

Select the class declaration name. `targetBaseClassFqn` must name its direct superclass. `delegateOtherMembers` controls forwarding of inherited members and `generateGetter` controls access to the delegate.

- **Required** `pathInProject: string`, `classStartLine: int`, `classStartColumn: int`, `classEndLine: int`, `classEndColumn: int`, `targetBaseClassFqn: string`, `fieldName: string`, `delegateOtherMembers: bool`, `generateGetter: bool`, `checkoutPath: string`

## Change signatures, receivers and members

This fork has no standalone Change Visibility tool or F6 Move Static Members tool. If widening an instance method manually, look for same-signature methods in subclasses. A formerly private call can start dispatching to an override even when the project compiles.

### java_change_signature_add_parameter

Place `line` and `column` in the target method. `parameterPosition` is 1-based in the resulting signature. Use a resolvable Java type and a Java expression that works at every affected call site.

- **Required** `pathInProject: string`, `line: int`, `column: int`, `parameterName: string`, `parameterType: string`, `parameterPosition: int`, `defaultCallSiteExpression: string`, `checkoutPath: string`

### java_introduce_parameter_object

Select the method declaration name and supply a nonempty, duplicate-free list of its parameter names. For `placement=new_top_level`, give `className` and `targetPackage`. For `new_inner_class`, give `className` only. For `existing_class`, give `existingClassFqn` only. Supply both boolean policy choices explicitly.

- **Required** `pathInProject: string`, `methodStartLine: int`, `methodStartColumn: int`, `methodEndLine: int`, `methodEndColumn: int`, `parameterNames: string[]`, `placement: string`, `generateAccessors: bool`, `escalateVisibility: bool`, `checkoutPath: string`
- **Optional** `className: string = null`, `targetPackage: string = null`, `existingClassFqn: string = null`

### java_replace_method_with_method_object

Select the method declaration name. Give the new inner class and its extracted method distinct, meaningful names. The original method delegates to the verified entry method. Private helpers stay on the original class (`movedHelpers: []`).

- **Required** `pathInProject: string`, `methodStartLine: int`, `methodStartColumn: int`, `methodEndLine: int`, `methodEndColumn: int`, `methodObjectClassName: string`, `methodObjectMethodName: string`, `checkoutPath: string`

### java_make_static

Select the method or inner-class declaration name. `classParameterName` names an explicit enclosing-instance parameter. When passing fields, align each field declaration range with its new parameter name in the five parallel lists.

- **Required** `pathInProject: string`, `startLine: int`, `startColumn: int`, `endLine: int`, `endColumn: int`, `replaceUsages: bool`, `generateDelegate: bool`, `checkoutPath: string`
- **Optional** `classParameterName: string = null`, `fieldStartLines: int[] = []`, `fieldStartColumns: int[] = []`, `fieldEndLines: int[] = []`, `fieldEndColumns: int[] = []`, `fieldParameterNames: string[] = []`

### java_convert_to_instance_method

Select the static method declaration name. When a rule reads the state of one existing domain parameter, `targetKind=parameter` can move the rule onto that type without creating a class or a receiver. Supply all four coordinates of the parameter’s name. Check what access callers in other packages need. With `targetKind=containing_class`, omit the receiver coordinates. Omit `newVisibility` to retain visibility or use `public`, `protected`, `private`, or `packageLocal`. Set `confirmInterfaceImplementations` only when the change to implementations is authorized.

- **Required** `pathInProject: string`, `methodStartLine: int`, `methodStartColumn: int`, `methodEndLine: int`, `methodEndColumn: int`, `targetKind: string`, `checkoutPath: string`
- **Optional** `targetStartLine: int = null`, `targetStartColumn: int = null`, `targetEndLine: int = null`, `targetEndColumn: int = null`, `newVisibility: string = null`, `confirmInterfaceImplementations: bool = false`

### java_encapsulate_fields

Supply aligned ranges and getter/setter names for the selected fields, plus the access policies. `fieldsVisibility` accepts `asIs` (also the behavior when omitted), `private`, `protected`, or `packageLocal`. `accessorsVisibility` accepts `public`, `protected`, `packageLocal`, or `private`.

- **Required** `pathInProject: string`, `fieldStartLines: int[]`, `fieldStartColumns: int[]`, `fieldEndLines: int[]`, `fieldEndColumns: int[]`, `getterNames: string[]`, `setterNames: string[]`, `accessorsVisibility: string`, `encapsulateGet: bool`, `encapsulateSet: bool`, `useAccessorsWhenAccessible: bool`, `checkoutPath: string`
- **Optional** `fieldsVisibility: string = null`

### java_delete_unused

Select the exact declaration name of an unused private method, private nested class or standalone local. IntelliJ must confirm the finding. Check the diff for preserved calls. Avoid the legacy `java_safe_delete` tool for cleanup.

- **Required** `pathInProject: string`, `startLine: int`, `startColumn: int`, `endLine: int`, `endColumn: int`, `checkoutPath: string`

After a clean refusal or an unavailable tool, check the original linter's rule and location. Distinguish an unused declaration from an overwritten initializer. Remove only what is redundant, preserving evaluation, conversions, exceptions and resource lifetime.

Suppress only when you can explain why the code must stay. Use the project's narrowest rule-specific suppression on the affected declaration and record the reason. For example, a resource may exist solely for automatic closing. A tool refusal alone justifies neither suppression nor deletion. If the behavior is unclear, report the unresolved finding for review.

## Extract and change type hierarchies

### java_extract_interface

Select the source class name and one or more eligible public member names (instance methods or static final fields). Give the new interface a simple name. Omit `targetPackage` or pass an empty string to use the source package.

- **Required** `pathInProject: string`, `sourceClassStartLine: int`, `sourceClassStartColumn: int`, `sourceClassEndLine: int`, `sourceClassEndColumn: int`, `memberStartLines: int[]`, `memberStartColumns: int[]`, `memberEndLines: int[]`, `memberEndColumns: int[]`, `interfaceName: string`, `checkoutPath: string`
- **Optional** `targetPackage: string = null`

### java_extract_superclass

Select the source class name and eligible public instance methods or public static final fields. Creates a new abstract superclass. Omit `targetPackage` or pass an empty string to use the source package.

- **Required** `pathInProject: string`, `sourceClassStartLine: int`, `sourceClassStartColumn: int`, `sourceClassEndLine: int`, `sourceClassEndColumn: int`, `memberStartLines: int[]`, `memberStartColumns: int[]`, `memberEndLines: int[]`, `memberEndColumns: int[]`, `superclassName: string`, `checkoutPath: string`
- **Optional** `targetPackage: string = null`

### java_pull_members_up

Select the subclass name and member declaration names. `targetSuperclassFqn` must be the qualified name of its existing direct superclass.

- **Required** `pathInProject: string`, `sourceSubclassStartLine: int`, `sourceSubclassStartColumn: int`, `sourceSubclassEndLine: int`, `sourceSubclassEndColumn: int`, `memberStartLines: int[]`, `memberStartColumns: int[]`, `memberEndLines: int[]`, `memberEndColumns: int[]`, `targetSuperclassFqn: string`, `checkoutPath: string`

### java_push_members_down

Select the superclass name and member declaration names. `targetSubclassFqns` contains the qualified names of the direct subclasses receiving the members.

- **Required** `pathInProject: string`, `sourceSuperclassStartLine: int`, `sourceSuperclassStartColumn: int`, `sourceSuperclassEndLine: int`, `sourceSuperclassEndColumn: int`, `memberStartLines: int[]`, `memberStartColumns: int[]`, `memberEndLines: int[]`, `memberEndColumns: int[]`, `targetSubclassFqns: string[]`, `checkoutPath: string`

### java_use_interface_where_possible

Select the source class declaration name in its defining file and specify an existing interface supertype by qualified name. IntelliJ determines which type usages can be widened.

- **Required** `pathInProject: string`, `sourceClassStartLine: int`, `sourceClassStartColumn: int`, `sourceClassEndLine: int`, `sourceClassEndColumn: int`, `targetInterfaceFqn: string`, `checkoutPath: string`
