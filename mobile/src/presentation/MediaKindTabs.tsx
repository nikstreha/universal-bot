import React from 'react';
import {Pressable, StyleSheet, Text, View} from 'react-native';
import type {MediaKindFilter} from '../domain/models';
import type {GridPalette} from './MediaGrid';

const labels = {all: 'Все', photo: 'Фото', video: 'Видео'};

export function MediaKindTabs({kind, onChange, color}: {
  kind: MediaKindFilter;
  onChange: (kind: MediaKindFilter) => void;
  color: GridPalette;
}) {
  return <View style={styles.tabs}>
    {(['all', 'photo', 'video'] as const).map(value => {
      const selected = value === kind;
      return <Pressable key={value} accessibilityRole="button" accessibilityState={{selected}}
        onPress={() => onChange(value)} style={({pressed}) => [styles.tab, {
          borderColor: selected ? color.accent : color.line, backgroundColor: color.surface,
          opacity: pressed ? 0.65 : 1,
        }]}>
        <Text numberOfLines={1} style={{color: selected ? color.ink : color.muted, fontWeight: selected ? '600' : '400'}}>
          {labels[value]}
        </Text>
      </Pressable>;
    })}
  </View>;
}

const styles = StyleSheet.create({
  tabs: {flexDirection: 'row', gap: 8, paddingHorizontal: 16, paddingBottom: 8},
  tab: {flex: 1, minWidth: 0, minHeight: 44, alignItems: 'center', justifyContent: 'center',
    paddingHorizontal: 8, borderWidth: 1, borderRadius: 6},
});
