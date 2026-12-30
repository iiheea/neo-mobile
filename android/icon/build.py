"""Rain: split raindrop. All coordinates are in Android adaptive icon units."""
from pathlib import Path
from math import cos,sin,radians,hypot

here=Path(__file__).resolve().parent
res=here.parent/'app/src/main/res'
def save(name,text):
    name.parent.mkdir(parents=True,exist_ok=True)
    name.write_text(text+'\n',encoding='utf8',newline='\n')

def xy(p):return ' '.join(f'{x:.4f}'.rstrip('0').rstrip('.') for x in p)
def polar(angle,radius=20):
    a=radians(angle);return (54+radius*cos(a),59+radius*sin(a))

# Both halves of the waterline end on one circle. The upper sides join
# the circle at -30 and 210 degrees; the small cap has a horizontal tangent.
right,left=polar(-30),polar(210)
end1,end2=polar(151),polar(133)
start2=polar(-12)
def tangent(theta,span):
    a=radians(theta);x,y=polar(theta)
    p=x-span*sin(a),y+span*cos(a)
    assert abs((x-54)*(p[0]-x)+(y-59)*(p[1]-y))<1e-8
    return p
def arc(p):return 'A20 20 0 0 1 '+xy(p)
tip='M54 26.5 C55.1 26.5 55.7 27.15 56.55 28.2'
east=f'C61.5 34.315 {xy(tangent(-30,-7))} {xy(right)}'
west=f'C{xy(tangent(210,7))} 46.5 34.315 51.45 28.2 C52.3 27.15 52.9 26.5 54 26.5 Z'
crest=f'C62 61 45.2 51.4 {xy(end1)}'
trough=f'C50.7 59.3 66.9 67.3 {xy(start2)}'
top=f'{tip} {east} {crest} {arc(left)} {west}'
base=f'M{xy(end2)} {trough} {arc(end2)} Z'
mark=top+' '+base
rect='M0 0 H108 V108 H0 Z'
sky=[('porcelain',rect,(36,18,72,91),'FFFFFF F5F9FF E1EAFE')]
layers=[
    ('tide',top,(44,32,58,66),'4AB7FF 7EF3FF 0085FB 2434D5'),
    ('fold',f'{tip} {east} {crest} C39.7 52.7 57.8 39.4 54 26.5 Z',
        (68,37,41,67),'168AFF 70F5FF 2895FF 3130D4 1C1476'),
    ('swell',f'M{xy(right)} {crest} C43.4 50.2 63.5 53.9 {xy(right)} Z',
        (67,48,39,66),'AEFCFF 38CDFF 2074FF 3231D2'),
    ('glint',f'M51.45 28.2 C46.5 34.315 {xy(tangent(210,7))} {xy(left)} A20 20 0 0 0 34 59 C35.2 50.4 43.7 39.6 51.45 28.2 Z',
        (48,33,34,60),'BCFFFF E5FFFF 00ACFF'),
    ('wave',base,(69,55,47,80),'11E6FF 009DFF 1552ED 4232CD'),
    ('depth',f'M{xy(end2)} C50.5 65.1 63.8 77.4 74 59 {arc(end2)} Z',
        (73,60,43,76),'00CFFF 007AFF 4653FD 6465FF'),
    ('edge',f'M{xy(end2)} {trough} C67.4 69.9 51 60.9 {xy(end2)} Z',
        (70,57,42,73),'85FDFF 27C8FF 4841DB'),
]
def stops(palette):
    colors=palette.split()
    return [(round(i/(len(colors)-1),5),c) for i,c in enumerate(colors)]
def gradient(layer):
    name,_,(x,y,u,v),palette=layer
    body=''.join(f'<stop offset="{i}" stop-color="#{c}"/>' for i,c in stops(palette))
    return f'<linearGradient id="{name}" gradientUnits="userSpaceOnUse" x1="{x}" y1="{y}" x2="{u}" y2="{v}">{body}</linearGradient>'
def svg(view='18 18 72 72'):
    return f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="{view}" width="1024" height="1024">'
def painted(layers):
    return '\n'.join(f'<path fill="url(#{k})" d="{d}"/>' for k,d,*_ in layers)
symbol=f'<path fill-rule="evenodd" d="{mark}"/>'
save(here/'Rain.svg',svg()+f'<g fill="#102645">{symbol}</g></svg>')
save(here/'Rain-icon.svg',svg()+'\n<defs>\n'+'\n'.join(map(gradient,sky+layers))+'\n</defs>\n<rect x="18" y="18" width="72" height="72" rx="16.5" fill="url(#porcelain)"/>\n'+painted(layers)+'\n</svg>')
save(here/'Rain-drop.svg',svg()+'\n<defs>\n'+'\n'.join(map(gradient,layers))+'\n</defs>\n'+painted(layers)+'\n</svg>')
def android(layer):
    key,d,(x,y,u,v),colors=layer
    items=''.join(f'<item android:offset="{i}" android:color="#{c}"/>' for i,c in stops(colors))
    return f'''    <path android:name="{key}" android:pathData="{d}">
        <aapt:attr name="android:fillColor"><gradient android:type="linear" android:startX="{x}" android:startY="{y}" android:endX="{u}" android:endY="{v}">{items}</gradient></aapt:attr>
    </path>'''
for name,parts in [('sky',sky),('symbol',layers),('mono',[])]:
    children='\n'.join(map(android,parts)) if parts else f'    <path android:fillColor="#FFFFFFFF" android:pathData="{mark}"/>'
    save(res/f'drawable/rain_{name}.xml',f'''<vector xmlns:android="http://schemas.android.com/apk/res/android" xmlns:aapt="http://schemas.android.com/aapt" android:width="108dp" android:height="108dp" android:viewportWidth="108" android:viewportHeight="108">
{children}
</vector>''')
for api in (26,33):
    mono='\n    <monochrome android:drawable="@drawable/rain_mono"/>' if api>=33 else ''
    save(res/f'mipmap-anydpi-v{api}/rain_launcher.xml',f'''<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">
    <background android:drawable="@drawable/rain_sky"/>
    <foreground android:drawable="@drawable/rain_symbol"/>{mono}
</adaptive-icon>''')
guides=''.join(f'<path d="M{x} 18 V89"/>' for x in (34,54,74))
guides+=''.join(f'<path d="M20 {y} H88"/>' for y in (26.5,49,59,79))
for p in (right,left,end1,end2,start2):
    assert abs(hypot(p[0]-54,p[1]-59)-20)<1e-8
    guides+=f'<path d="M54 59 L{xy(p)}"/><circle cx="{p[0]}" cy="{p[1]}" r=".44" fill="#24384b"/>'
for angle in (-30,210):guides+=f'<path d="M{xy(tangent(angle,-12))} L{xy(tangent(angle,12))}"/>'
save(here/'Rain-construction.svg',svg('0 0 108 108')+f'''<rect width="108" height="108" fill="#fafafa"/>
<defs><pattern id="p" width="1" height="1" patternUnits="userSpaceOnUse"><path d="M0 1 L1 0" stroke="#828d97" stroke-width=".17"/></pattern></defs>
<g fill="url(#p)" stroke="#162936" stroke-width=".32">{symbol}</g>
<g fill="none" stroke="#8293a4" stroke-width=".12"><circle cx="54" cy="59" r="20"/>{guides}</g>
<g fill="none" stroke="#283d54" stroke-width=".18"><path d="M54 59 H81 M25 26.5 V79 M34 85 H74"/></g>
<g font-family="Arial" font-size="2.5" fill="#24384b"><text x="82" y="58">R20</text><text x="17" y="53">52.5</text><text x="50" y="89">40</text><text x="15" y="13" font-size="3.1">Rain / 108</text></g></svg>''')
