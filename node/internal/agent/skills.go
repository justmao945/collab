package agent

import (
	"collab/node/internal/model"
	"collab/node/internal/skills"
	"collab/node/internal/tools"
)

func discoverWorkerSkills(root, dataDir string) ([]model.SkillSnapshot, string, error) {
	snaps, err := skills.Discover(root, dataDir)
	if err != nil {
		return nil, "", err
	}
	catalog, err := skills.FormatCatalog(snaps)
	if err != nil {
		return nil, "", err
	}
	if len(snaps) == 0 {
		snaps = nil
	}
	return snaps, catalog, nil
}

func applyWorkerSkills(setup *workerSetup, snaps []model.SkillSnapshot) {
	if setup == nil || setup.registry == nil {
		return
	}
	list := make([]tools.Skill, 0, len(snaps))
	for _, s := range snaps {
		list = append(list, tools.Skill{
			Name: s.Name, Source: s.Source, Dir: s.Dir, SHA256: s.SHA256,
		})
	}
	setup.registry.SetSkills(list)
}
