import xml.etree.ElementTree as E
r=E.parse('/usr/share/vulkan/registry/vk.xml').getroot()
allowed={}
for ext in r.findall('extensions/extension'):
    if ext.get('platform') or 'vulkan' not in ext.get('supported','').split(',') or ext.get('provisional')=='true': continue
    for ty in ext.findall('require/type'):
        allowed.setdefault(ty.get('name'),set()).add(ext.get('name'))
for core in r.findall('feature'):
    if 'vulkan' not in core.get('api','').split(','): continue
    major,minor=map(int,core.get('number').split('.'))
    for ty in core.findall('require/type'):
        allowed.setdefault(ty.get('name'),set()).add(f'api>=VK_MAKE_API_VERSION(0,{major},{minor},0)')
types=r.findall('types/type')
for t in types:
    if t.get('alias'):
        allowed.setdefault(t.get('alias'),set()).update(allowed.get(t.get('name'),set()))
for t in types:
    name=t.get('name')
    if not name or t.get('alias') or 'VkPhysicalDeviceFeatures2' not in t.get('structextends','').split(','): continue
    fields=[m.findtext('name') for m in t.findall('member') if m.findtext('type')=='VkBool32']
    st=next((m.get('values') for m in t.findall('member') if m.findtext('name')=='sType'),None)
    cond=allowed.get(name)
    if not cond or not fields or not st: continue
    print('if ('+' || '.join(c if c.startswith('api>=') else f'has("{c}")' for c in sorted(cond))+') {')
    print(f'{name} f={{.sType={st}}}; VkPhysicalDeviceFeatures2 q={{.sType=VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2,.pNext=&f}}; vkGetPhysicalDeviceFeatures2(gpu,&q);')
    for field in fields: print(f'printf("feature,{name}.{field},%u\\n",f.{field});')
    print('}')
t=next(t for t in types if t.get('name')=='VkPhysicalDeviceFeatures')
print('VkPhysicalDeviceFeatures base; vkGetPhysicalDeviceFeatures(gpu,&base);')
for m in t.findall('member'):
    f=m.findtext('name')
    print(f'printf("feature,VkPhysicalDeviceFeatures.{f},%u\\n",base.{f});')

