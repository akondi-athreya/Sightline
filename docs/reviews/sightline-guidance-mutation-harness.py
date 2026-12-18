import os, shutil, subprocess, sys, re
QA="/tmp/qa"
JAVA_HOME=f"{QA}/jdk-17.0.13+11"
KOTLINC=f"{QA}/kotlinc/bin/kotlinc"
env=dict(os.environ, JAVA_HOME=JAVA_HOME, PATH=f"{JAVA_HOME}/bin:{QA}/kotlinc/bin:"+os.environ["PATH"])
STD=f"{QA}/kotlinc/lib/kotlin-stdlib.jar"
CP=f".:/tmp/qa/out/main:/tmp/qa/out/test:{QA}/junit.jar:{QA}/hamcrest.jar:{STD}"

MUT = {
 "M1_invert_horizontal_sign": [(
   "        if (deltaCx > POSITION_TOLERANCE) {\n            return GuidanceVerb.MOVE_RIGHT\n        }\n        if (deltaCx < -POSITION_TOLERANCE) {\n            return GuidanceVerb.MOVE_LEFT\n        }",
   "        if (deltaCx > POSITION_TOLERANCE) {\n            return GuidanceVerb.MOVE_LEFT\n        }\n        if (deltaCx < -POSITION_TOLERANCE) {\n            return GuidanceVerb.MOVE_RIGHT\n        }")],
 "M2_invert_vertical_sign": [(
   "        if (deltaCy > POSITION_TOLERANCE) {\n            return GuidanceVerb.MOVE_DOWN\n        }\n        if (deltaCy < -POSITION_TOLERANCE) {\n            return GuidanceVerb.MOVE_UP\n        }",
   "        if (deltaCy > POSITION_TOLERANCE) {\n            return GuidanceVerb.MOVE_UP\n        }\n        if (deltaCy < -POSITION_TOLERANCE) {\n            return GuidanceVerb.MOVE_DOWN\n        }")],
 "M3_disable_ema_alpha_1": [("const val EMA_ALPHA = 0.35f","const val EMA_ALPHA = 1.0f")],
 "M4_persist_window_0ms": [("const val VERB_PERSIST_MS = 250L","const val VERB_PERSIST_MS = 0L")],
 "M5_aligned_enter_4": [("const val ALIGNED_ENTER_FRAMES = 5","const val ALIGNED_ENTER_FRAMES = 4")],
 "M6_aligned_exit_5_symmetric": [("const val ALIGNED_EXIT_FRAMES = 3","const val ALIGNED_EXIT_FRAMES = 5")],
 "M7_remove_div_by_zero_guard": [(
   "        if (!blended.isValid()) {",
   "        if (false && !blended.isValid()) {")],
}

def run(name, edits):
    d=f"/tmp/qa/mut/{name}"
    shutil.rmtree(d, ignore_errors=True)
    os.makedirs(d+"/src", exist_ok=True); os.makedirs(d+"/out/main", exist_ok=True); os.makedirs(d+"/out/test", exist_ok=True)
    for f in ["Geometry.kt","GuidanceVerb.kt","GuidanceState.kt","GuidanceSolver.kt"]:
        shutil.copy(f"{QA}/src/{f}", f"{d}/src/{f}")
    p=f"{d}/src/GuidanceSolver.kt"
    if name.startswith("M7"):
        s=open(p).read()
        # comment out the whole guard block body by neutering the condition
        for a,b in edits: 
            assert a in s, (name,"anchor missing")
            s=s.replace(a,b)
        open(p,"w").write(s)
    else:
        s=open(p).read()
        for a,b in edits:
            assert a in s, (name,"anchor missing")
            s=s.replace(a,b,1)
        open(p,"w").write(s)
    c1=subprocess.run([KOTLINC,"-jvm-target","17","-d",f"{d}/out/main"]+[f"{d}/src/{f}" for f in ["Geometry.kt","GuidanceVerb.kt","GuidanceState.kt","GuidanceSolver.kt"]],capture_output=True,text=True,env=env)
    if c1.returncode!=0:
        return f"{name}: COMPILE_ERROR\n{c1.stderr[-1500:]}"
    c2=subprocess.run([KOTLINC,"-jvm-target","17","-cp",f"{d}/out/main:{QA}/junit.jar:{QA}/hamcrest.jar:{STD}","-d",f"{d}/out/test",f"{QA}/test/GuidanceSolverTest.kt"],capture_output=True,text=True,env=env)
    if c2.returncode!=0:
        return f"{name}: TEST_COMPILE_ERROR\n{c2.stderr[-1500:]}"
    cp=f".:{d}/out/main:{d}/out/test:{QA}/junit.jar:{QA}/hamcrest.jar:{STD}"
    r=subprocess.run([f"{JAVA_HOME}/bin/java","-cp",cp,"Run"],capture_output=True,text=True,env=env,cwd=QA)
    out=r.stdout.replace("Picked up JAVA_TOOL_OPTIONS: -XX:CompressedClassSpaceSize=64m -XX:ReservedCodeCacheSize=64m\n","")
    fails=[l for l in out.splitlines() if l.startswith("FAIL:")]
    summary=[l for l in out.splitlines() if l.startswith("TESTS_RUN")]
    return f"{name}: {summary[0] if summary else 'NO SUMMARY'} | killed={'YES' if fails else 'NO'}\n    failing: " + "; ".join(f.split("::")[0].replace("FAIL: ","").strip() for f in fails)

print("=== BASELINE (unmutated copy, same harness) ===")
base=dict(MUT); MUT={"M0_baseline":[]}; print(run("M0_baseline",[])); MUT=base
for n,e in MUT.items():
    print("===",n,"===")
    print(run(n,e))
