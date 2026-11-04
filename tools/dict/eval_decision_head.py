import csv, collections, math, random
import torch, torch.nn as nn

DATA = r"C:\apps\dsh_workspace\pinyin-ime\engine\build\calibration-data.csv"
NF = 6

def load():
    g = collections.defaultdict(list)
    with open(DATA, encoding="utf-8") as f:
        for r in csv.DictReader(f):
            g[int(r["sample"])].append(r)
    return [x for x in g.values() if sum(1 for r in x if int(r["correct"]) == 1) == 1]

def feats(rows, prior):
    out = []
    for i, r in enumerate(rows):
        lp = float(r["logProb"]); freq = int(r["wordFreq"])
        out.append([math.log(max(lp,1e-9)), math.log(1+max(freq,0)),
                    float(int(r["len"])), float(i), float(int(r["contextLen"])),
                    prior.get(i, 0.01)])
    return torch.tensor(out, dtype=torch.float32)

def main():
    groups = load(); random.seed(20261104); random.shuffle(groups)
    k = int(len(groups)*0.7); train, test = groups[:k], groups[k:]
    prior = collections.defaultdict(lambda:[0,0])
    for g in train:
        for i,r in enumerate(g):
            prior[i][1]+=1
            if int(r["correct"])==1: prior[i][0]+=1
    pr = {i:(h+1)/(t+2) for i,(h,t) in prior.items()}
    td = [(feats(g,pr), next(i for i,r in enumerate(g) if int(r["correct"])==1)) for g in train]
    sd = [(feats(g,pr), next(i for i,r in enumerate(g) if int(r["correct"])==1)) for g in test]
    allf = torch.cat([f for f,_ in td]); mean = allf.mean(0); std = allf.std(0).clamp(min=1e-6)
    norm = lambda x: (x-mean)/std
    class M(nn.Module):
        def __init__(s):
            super().__init__(); s.n = nn.Sequential(nn.Linear(NF,32),nn.ReLU(),nn.Linear(32,1))
        def forward(s,x): return s.n(x).squeeze(-1)
    m = M(); opt = torch.optim.Adam(m.parameters(), lr=3e-3)
    for e in range(40):
        for f,t in td:
            loss = torch.nn.functional.cross_entropy(m(norm(f)).unsqueeze(0), torch.tensor([t]))
            opt.zero_grad(); loss.backward(); opt.step()
    # top1 准确率 + ECE（软标签，温度 T 缩放）
    def eval_T(T):
        hits=0; conf=0.0; buckets=[[] for _ in range(10)]
        for f,t in sd:
            with torch.no_grad():
                p = torch.softmax(m(norm(f))/T, dim=0)
            idx = int(torch.argmax(p)); c = float(p[idx])
            hits += (idx==t); conf += c
            buckets[min(9,int(c*10))].append((c, idx==t))
        acc = hits/len(sd); avg = conf/len(sd)
        ece = 0.0
        for b in buckets:
            if not b: continue
            ba = sum(1 for _,h in b if h)/len(b); bc = sum(c for c,_ in b)/len(b)
            ece += len(b)/len(sd)*abs(ba-bc)
        return acc, avg, ece
    print("test %d 条样本" % len(sd))
    for T in (1.0, 0.5, 2.0, 3.0, 4.0):
        a,c,e = eval_T(T)
        print("  T=%.1f  准确率 %.1f%%  平均置信度 %.1f%%  ECE %.4f" % (T, a*100, c*100, e))
    # 基线（列表第 0 个）
    base = sum(1 for f,t in sd if t==0)/len(sd)
    print("  基线（列表第 0 个正确）：%.1f%%" % (base*100))
    # 高置信度自动上屏：置信度 >= 阈值 时接受，量错率
    for T in (0.5, 1.0, 2.0):
        for th in (0.9, 0.95, 0.99):
            ok=0; bad=0; skipped=0
            for f,t in sd:
                with torch.no_grad():
                    p = torch.softmax(m(norm(f))/T, dim=0)
                idx=int(torch.argmax(p)); c=float(p[idx])
                if c>=th:
                    ok += (idx==t); bad += (idx!=t)
                else:
                    skipped+=1
            acc = ok/(ok+bad) if ok+bad else 1.0
            print("  T=%.1f 阈值 %.2f：自动接受 %d 条（%.1f%%），其中错 %d 条（错误率 %.1f%%），放弃 %d 条"
                  % (T, th, ok+bad, 100.0*(ok+bad)/len(sd), bad, 100.0*bad/max(ok+bad,1), skipped))

main()
