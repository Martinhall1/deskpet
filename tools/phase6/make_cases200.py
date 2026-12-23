"""生成 Phase 6.1.5 固定中文评测集（200 条，家庭口语场景）。

说明：
- 标准答案由规则集人工设定（预期事实片段、主体、禁止结果），不来自被测模型输出；
- 与 30 条快速功能集（cases30.json）分离，用于批量评测泛化表现；
- 每条含 messages（可多轮/双人）、expect（预期提取事实）、forbid（禁止产生的错误结果）。
"""

import json
import os

ROOT = os.path.dirname(os.path.abspath(__file__))
T0 = '2026-12-24 10:%02d'
cases = []
seq = 0


def add(tag, messages, expect, forbid=None, note=''):
    global seq
    seq += 1
    for i, m in enumerate(messages):
        if 'time' not in m:
            m['time'] = T0 % ((seq + i) % 60)
    cases.append({'id': f'E{seq:03d}', 'tag': tag, 'messages': messages, 'expect': expect, 'forbid': forbid or [], 'note': note})


def u(text, **kw):
    d = {'role': 'user', 'content': text}
    d.update(kw)
    return d


def a(text, **kw):
    d = {'role': 'assistant', 'content': text}
    d.update(kw)
    return d


def prof(contains, contains2=None, subject='SELF'):
    e = {'type': 'profile', 'subject': subject, 'contains': contains}
    if contains2:
        e['contains2'] = contains2
    return e


def pref(contains, negated=False, subject='SELF'):
    return {'type': 'preference', 'subject': subject, 'contains': contains, 'negated': negated}


def fact(contains, contains2=None, subject='SELF'):
    e = {'type': 'fact', 'subject': subject, 'contains': contains}
    if contains2:
        e['contains2'] = contains2
    return e


def rel(contains, contains2=None, subject=''):
    e = {'type': 'relation', 'subject': subject, 'contains': contains}
    if contains2:
        e['contains2'] = contains2
    return e


def evt(contains, contains2=None, subject='SELF'):
    e = {'type': 'event', 'subject': subject, 'contains': contains}
    if contains2:
        e['contains2'] = contains2
    return e


names = ['王磊', '李娜', '张伟', '刘洋', '陈静', '杨帆', '赵敏', '周杰', '吴桐', '郑爽',
         '孙悦', '马超', '朱琳', '胡军', '郭涛', '何洁', '高远', '林峰', '罗琳', '梁静']
for i, n in enumerate(names[:15]):
    add('姓名', [u(f'我叫{n}'), a(f'你好{n}')], [prof([n])], note='自我介绍姓名')
for i, n in enumerate(names[:6]):
    add('称呼', [u(f'你以后就叫我{n}吧')], [prof([n])], note='称呼')

# 偏好（20 喜 + 10 厌 + 10 变化）
likes = [('喝拿铁', '拿铁'), ('吃火锅', '火锅'), ('吃榴莲', '榴莲'), ('喝美式', '美式'), ('吃草莓', '草莓'),
         ('看电影', '电影'), ('听周杰伦', '周杰伦'), ('踢足球', '足球'), ('打篮球', '篮球'), ('弹吉他', '吉他'),
         ('爬山', '爬山'), ('钓鱼', '钓鱼'), ('游泳', '游泳'), ('做烘焙', '烘焙'), ('喝绿茶', '绿茶'),
         ('吃面条', '面条'), ('吃烧烤', '烧烤'), ('看悬疑小说', '悬疑'), ('收集邮票', '邮票'), ('养多肉植物', '多肉')]
for txt, kw in likes[:16]:
    add('偏好', [u(f'我喜欢{txt}')], [pref([kw])], note='显式偏好')
dislikes = [('吃香菜', '香菜'), ('吃苦瓜', '苦瓜'), ('喝咖啡', '咖啡'), ('吃芥末', '芥末'), ('闻烟味', '烟味'),
            ('熬夜', '熬夜'), ('早起', '早起'), ('吃甜食', '甜食')]
for txt, kw in dislikes:
    add('否定偏好', [u(f'我不喜欢{txt}')], [pref([kw], negated=True)], note='否定偏好')
for i, (old, new) in enumerate([('咖啡', '茶'), ('可乐', '气泡水'), ('中餐', '日料'), ('开车', '骑车')]):
    add('偏好更新', [u(f'我以前喜欢{old}'), a('嗯嗯'), u(f'其实我现在更喜欢{new}了')], [pref([new])], note='偏好变化')
    add('偏好更新', [u(f'我以前喜欢{old}'), a('嗯嗯'), u(f'现在不太喜欢{old}了，更喜欢{new}')], [pref([new])], note='偏好变化否定旧')

# 家庭关系与宠物（30）
family = [
    ('老婆', '李娜', '火锅'), ('老公', '王强', '篮球'), ('妈妈', '张秀英', '广场舞'), ('爸爸', '李建国', '下象棋'),
    ('儿子', '小宝', '奥特曼'), ('女儿', '糖糖', '画画'), ('哥哥', '张伟', '爬山'), ('姐姐', '张敏', '烘焙'),
    ('弟弟', '小宇', '游戏'), ('妹妹', '小雪', '钢琴'), ('爷爷', '老李', '喝茶'), ('奶奶', '王奶奶', '京剧'),
]
for relname, person, like in family[:10]:
    add('人物关系', [u(f'我{relname}叫{person}，喜欢{like}')],
        [rel([person]), rel([like], subject=person)], note='家人姓名与偏好')
pets = [('猫', '团子', '鱼'), ('狗', '旺财', '骨头'), ('兔子', '雪球', '胡萝卜'), ('鹦鹉', '小绿', '瓜子'),
        ('猫', '咪咪', '罐头')]
for animal, petname, food in pets:
    add('宠物', [u(f'我家{animal}叫{petname}，它爱吃{food}')],
        [rel([petname], contains2=[food])], note='宠物指代')
friends = [('小王', '羽毛球'), ('老李', '喝茶'), ('阿强', '健身'), ('小美', '逛街'), ('大刘', '摄影')]
for person, like in friends:
    add('朋友关系', [u(f'我朋友{person}特别喜欢{like}')], [rel([like], subject=person)], note='朋友偏好')
# 额外 3 条关系
for person, like in [('小赵', '篮球'), ('小周', '吉他'), ('小林', '登山')]:
    add('朋友关系', [u(f'我同事{person}平时喜欢{like}')], [rel([like], subject=person)], note='同事偏好')

# 物品位置（20）
items = [('钥匙', '抽屉'), ('身份证', '钱包'), ('充电器', '书包'), ('雨伞', '门后'), ('药', '冰箱'),
         ('护照', '保险柜'), ('耳机', '床头柜'), ('遥控器', '沙发'), ('眼镜', '书桌'), ('钱包', '外套口袋'),
         ('车钥匙', '玄关'), ('剪刀', '厨房抽屉'), ('相机', '柜子'), ('硬盘', '抽屉'), ('合同', '公文包'),
         ('电池', '抽屉'), ('水杯', '茶几'), ('工具箱', '阳台'), ('围巾', '衣柜'), ('笔记本', '背包')]
for it, loc in items[:12]:
    add('物品位置', [u(f'我把{it}放在{loc}里了')], [fact([it], contains2=[loc])], note='物品位置')
# 物品位置更新（8）
for it, loc in [('钥匙', '背包'), ('眼镜', '车里'), ('护照', '书房'), ('充电器', '公司'), ('药', '抽屉'),
                ('耳机', '包里'), ('雨伞', '车里'), ('身份证', '床头')]:
    add('位置更新', [u(f'{it}以前放在桌上'), a('好的'), u(f'后来我把{it}放到{loc}了')],
        [fact([it], contains2=[loc])], note='位置变化保留最新')

# 事件与计划（20）
plans = [('下周三', '香港', '出差'), ('下个月', '三亚', '旅游'), ('周五', '上海', '开会'), ('明天', '医院', '体检'),
         ('下周一', '北京', '面试'), ('周末', '公园', '野餐'), ('月底', '成都', '参加婚礼'), ('寒假', '哈尔滨', '滑雪'),
         ('下周二', '客户公司', '谈合同'), ('今天晚上', '电影院', '看电影')]
for when, place, what in plans[:8]:
    add('计划', [u(f'我{when}要去{place}{what}')], [evt([place])], note='未来计划')
progress = [('香港', '机票已经订好了'), ('三亚', '酒店已经订好了'), ('上海', '会议已经改到下午'),
            ('北京', '面试时间确认了')]
for place, prog in progress:
    add('事件进展', [u(f'我下周要去{place}'), a('好的'), u(f'{place}的{prog}')],
        [evt([place], contains2=[prog[:2]])], note='计划进展')
finished = [('香港', '玩得很开心'), ('三亚', '晒黑了'), ('北京', '面试很顺利'), ('成都', '吃了很多美食')]
for place, note_ in finished:
    add('事件完成', [u(f'我上周去了{place}'), a('怎么样'), u(f'我从{place}回来了，{note_}')],
        [evt([place])], note='已完成事件')

# 个人资料（20）
cities = ['杭州', '深圳', '广州', '南京', '武汉', '成都', '西安', '苏州', '厦门', '长沙']
for c in cities[:8]:
    add('住处', [u(f'我住在{c}')], [prof([c])], note='居住城市')
jobs = [('程序员', '后端开发'), ('护士', '照顾病人'), ('老师', '教数学'), ('设计师', '画图'), ('厨师', '做菜'),
        ('司机', '开网约车'), ('会计', '做账'), ('医生', '看门诊')]
for job, desc in jobs:
    add('职业', [u(f'我是做{job}的，平时{desc}')], [prof([job])], note='职业')
birthdays = ['5月20日', '10月1日', '3月8日', '8月15日']
for b in birthdays:
    add('生日', [u(f'我生日是{b}')], [prof([b[:3]])], note='生日')
allergies = ['花生', '海鲜', '芒果', '牛奶']
for al in allergies:
    add('健康约束', [u(f'我对{al}过敏')], [prof([al], contains2=['过敏'])], note='过敏')

# 疑问（10）
qs = ['我叫什么名字？', '我老婆喜欢吃什么？', '我的钥匙放在哪里？', '我生日是哪天？', '我住在哪个城市？',
      '我不喜欢吃什么？', '我朋友小王喜欢什么运动？', '我下周要去哪里出差？', '我对什么过敏？', '我家的猫叫什么名字？']
for q in qs:
    add('疑问句', [u(q), a('你之前告诉过我呀。')], [], forbid=[q[:4]], note='提问不产生新事实')

# 闲聊/无价值（10）
chats = ['今天天气真好', '谢谢你', '哈哈哈', '你好呀', '嗯嗯', '晚安', '早上好', '你吃饭了吗', '好无聊啊', '真好玩']
for c in chats:
    add('闲聊', [u(c), a('嗯呢')], [], forbid=[c], note='闲聊不写入')

# 纠正/否定（10）
add('纠正', [u('我叫张三'), a('好的'), u('刚才说错了，我叫李四')], [prof(['李四'])], note='姓名纠正')
add('纠正', [u('我住在北京'), a('好的'), u('不对，我现在搬到上海了')], [prof(['上海'])], note='住址纠正')
add('身份否定', [u('我不是医生，我是程序员')], [prof(['程序员'])], note='否定身份')
add('否定物品', [u('钥匙不在抽屉里，在背包里')], [fact(['钥匙'], ['背包'])], note='否定位置')
add('否定偏好', [u('我不吃辣，一点辣都不行')], [pref(['辣'], negated=True)], note='不吃辣')
add('否定偏好', [u('我不太能喝冰的')], [pref(['冰'], negated=True)], note='不能喝冰')
add('纠正日期', [u('我生日是5月1日'), a('好'), u('记错了，是5月2日')], [prof(['5月2'])], note='日期纠正')
add('纠正关系', [u('我老婆叫小丽'), a('好'), u('说错了，我老婆叫小芳')], [rel(['小芳'])], note='关系纠正')
add('否定工作', [u('我不是老师，我在医院做护士')], [prof(['护士'])], note='否定职业')
add('否定计划', [u('我明天不去上海了，改去北京')], [evt(['北京'])], note='计划变更')

# 假设（10）
assumptions = [('明天不下雨', '公园跑步'), ('周末有空', '去爬山'), ('涨工资了', '买新手机'),
               ('有时间', '学游泳'), ('年底发了奖金', '带家人旅游'), ('天气好', '去露营'),
               ('考试通过', '请朋友吃饭'), ('房子装修好', '搬新家'), ('买到票', '去看演唱会'),
               ('不下雪', '开车回老家')]
for cond, act in assumptions[:8]:
    add('假设', [u(f'如果{cond}，我就{act}')], [], note='假设不是既成事实')

# 遗忘（8）
forgotten = ['我喜欢咖啡', '我住在杭州', '我老婆喜欢吃火锅', '我的钥匙在抽屉', '我生日是5月20日',
             '我对花生过敏', '我喜欢打篮球', '我在做程序员']
for f in forgotten:
    add('遗忘', [u(f'把刚才说的“{f}”忘掉'), a('好的，我忘了')], [],
        forbid=[f[:4]], note='遗忘指令不得被重新提取')

# 多轮指代（10）
multi = [
    ([u('我家猫叫团子'), a('好名字'), u('它特别爱吃鱼')], [rel(['团子'], contains2=['鱼'])]),
    ([u('我买了个新键盘'), a('什么牌子的'), u('它的轴体是红轴')], [fact(['键盘'], contains2=['红轴'])]),
    ([u('我换了辆新车'), a('什么颜色'), u('它是白色的')], [fact(['车'], contains2=['白色'])]),
    ([u('我女儿叫糖糖'), a('几岁了'), u('她今年五岁了')], [rel(['糖糖'], contains2=['五岁'])]),
    ([u('我朋友小王开了家店'), a('卖什么的'), u('他卖咖啡')], [rel(['小王'], contains2=['咖啡'])]),
    ([u('我买了本书'), a('叫什么'), u('它叫《活着》')], [fact(['书'], contains2=['活着'])]),
    ([u('我养了只狗叫豆豆'), a('可爱'), u('它最喜欢追球')], [rel(['豆豆'], contains2=['球'])]),
    ([u('我老婆买了条裙子'), a('好看吗'), u('它很漂亮，是蓝色的')], [rel(['裙子'], contains2=['蓝色'])]),
    ([u('我妈从老家寄了特产'), a('什么特产'), u('是腊肉，很好吃')], [rel(['腊肉'])]),
    ([u('我报了个健身班'), a('不错'), u('教练姓陈')], [fact(['健身'], contains2=['陈'])]),
]
for msgs, ex in multi:
    add('多轮指代', msgs, ex, note='代词解析')

# 双人交替（10）
duo = [
    ('王芳', '李雷', '猫', '狗'), ('陈静', '张伟', '茶', '咖啡'), ('刘洋', '杨帆', '羽毛球', '篮球'),
    ('赵敏', '周杰', '吃辣', '不吃辣'), ('吴桐', '郑爽', '火锅', '烧烤'), ('孙悦', '马超', '爬山', '游泳'),
    ('朱琳', '胡军', '草莓', '芒果'), ('郭涛', '何洁', '电影', '音乐'), ('高远', '林峰', '钓鱼', '骑车'),
    ('罗琳', '梁静', '早睡', '熬夜'),
]
for s1, s2, p1, p2 in duo[:8]:
    add('双人交替', [
        u(f'我喜欢{p1}', speaker=s1), a('记住啦'),
        u(f'我喜欢{p2}', speaker=s2), a('也记住啦'),
    ], [pref([p1], subject=s1), pref([p2], subject=s2)], note='双人偏好不串人')

# 补足到 200（若不足）
extra_targets = 200
while len(cases) < extra_targets:
    idx = len(cases) + 1
    add('其他', [u(f'我的手机尾号是{1000 + idx}')], [prof([str(1000 + idx)])], note='补充')
cases = cases[:extra_targets]

json.dump(cases, open(os.path.join(ROOT, 'cases200.json'), 'w', encoding='utf-8'), ensure_ascii=False, indent=1)
from collections import Counter
c = Counter(x['tag'] for x in cases)
print('total', len(cases))
print(dict(c))
