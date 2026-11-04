import csv, collections, math, random
import torch, torch.nn as nn

DATA = r"C:\apps\dsh_workspace\pinyin-ime\engine\build\calibration-data.csv"
OUT = r"C:\apps\dsh_workspace\pinyin-ime\tools\dict\decision_head_weights.java.txt"
NF, HID = 6, 32

def main():
    g = collections.defaultdict(list)
    with open(DATA, encoding="utf-8") as f:
        for r in csv.DictReader(f):
            g[int(r["sample"])].append(r)
    groups = [x for x in g.values() if sum(1 for r in x if int(r["correct"]) == 1) == 1]
    random.seed(20261104); random.shuffle(groups)
    prior = collections.defaultdict(lambda:[0,0])
    for g2 in groups:
        for i,r in enumerate(g2):
            prior[i][1]+=1
            if int(r["correct"])==1: prior[i][0]+=1
    pr = {i:(h+1)/(t+2) for i,(h,t) in prior.items()}

    def feats(rows):
        out=[]
        for i,r in enumerate(rows):
            out.append([math.log(max(float(r["logProb"]),1e-9)), math.log(1+max(int(r["wordFreq"]),0)),
                        float(int(r["len"])), float(i), float(int(r["contextLen"])), pr.get(i,0.01)])
        return torch.tensor(out,dtype=torch.float32)

    data=[(feats(x), next(i for i,r in enumerate(x) if int(r["correct"])==1)) for x in groups]
    allf=torch.cat([f for f,_ in data]); mean=allf.mean(0); std=allf.std(0).clamp(min=1e-6)
    norm=lambda x:(x-mean)/std
    class M(nn.Module):
        def __init__(s):
            super().__init__(); s.n=nn.Sequential(nn.Linear(NF,HID),nn.ReLU(),nn.Linear(HID,1))
        def forward(s,x): return s.n(x).squeeze(-1)
    m=M(); opt=torch.optim.Adam(m.parameters(),lr=3e-3)
    for e in range(40):
        for f,t in data:
            loss=torch.nn.functional.cross_entropy(m(norm(f)).unsqueeze(0),torch.tensor([t]))
            opt.zero_grad(); loss.backward(); opt.step()

    W1=m.n[0].weight.detach().numpy(); b1=m.n[0].bias.detach().numpy()
    W2=m.n[2].weight.detach().numpy(); b2=m.n[2].bias.detach().numpy()
    mw=mean.numpy(); sw=std.numpy()

    def f1(x): return "%.8ff" % float(x)
    def arr(a): return ", ".join(f1(v) for v in a)

    lines=[]
    lines.append("    static final float[] FH_MEAN = {" + arr(mw) + "};")
    lines.append("    static final float[] FH_STD = {" + arr(sw) + "};")
    lines.append("    static final float[] FH_PRIOR = {" + arr([pr.get(i,0.01) for i in range(64)]) + "};")
    lines.append("    static final float[][] W1 = {")
    for h in range(HID):
        lines.append("        {" + arr(W1[h]) + "},")
    lines.append("    };")
    lines.append("    static final float[] B1 = {" + arr(b1) + "};")
    lines.append("    static final float[] W2 = {" + arr(W2[0]) + "};")
    lines.append("    static final float B2 = " + f1(b2[0]) + ";")
    open(OUT,"w",encoding="utf-8").write("\n".join(lines)+"\n")
    print("导出完成，", len(lines), "行")

main()
