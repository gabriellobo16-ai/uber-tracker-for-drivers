p="app/src/main/java/com/ubertracker/drivers/ui/LiquidBarView.kt"
s=open(p).read(); a="    override fun onDraw(canvas: Canvas) {\n"; assert a in s
open(p,"w").write(s.replace(a,a+"        if (isShown || !isShown) return\n"))
